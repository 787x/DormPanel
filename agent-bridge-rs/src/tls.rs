use anyhow::{Context, Result, bail};
use fs2::FileExt;
use rcgen::{CertificateParams, DnType, KeyPair, SanType};
use rustls::ServerConfig;
use rustls::pki_types::{CertificateDer, PrivateKeyDer};
use sha2::{Digest, Sha256};
use std::fs::{self, File, OpenOptions};
use std::io::BufReader;
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use crate::config::BridgeConfig;

pub struct ServerLock {
    _file: File,
}

impl ServerLock {
    pub fn acquire(home: &Path) -> Result<Self> {
        fs::create_dir_all(home)?;
        let lock_path = home.join("server.lock");
        let file = OpenOptions::new()
            .create(true)
            .read(true)
            .write(true)
            .open(&lock_path)
            .with_context(|| format!("cannot open lock file {}", lock_path.display()))?;
        file.try_lock_exclusive()
            .map_err(|_| anyhow::anyhow!("another Agent Bridge instance is already running"))?;
        Ok(Self { _file: file })
    }

    pub fn is_locked(home: &Path) -> bool {
        let lock_path = home.join("server.lock");
        if !lock_path.exists() {
            return false;
        }
        match OpenOptions::new().read(true).write(true).open(&lock_path) {
            Ok(f) => match f.try_lock_exclusive() {
                Ok(()) => {
                    let _ = f.unlock();
                    false
                }
                Err(_) => true,
            },
            Err(_) => true,
        }
    }
}

pub fn tls_dir(home: &Path, config: &BridgeConfig) -> PathBuf {
    if let Some(slot) = &config.tls_slot {
        home.join("tls").join(slot)
    } else {
        home.to_path_buf()
    }
}

pub fn generate_tls(dir: &Path, lan: Option<&str>) -> Result<String> {
    fs::create_dir_all(dir)?;
    let mut params = CertificateParams::default();
    params
        .distinguished_name
        .push(DnType::CommonName, "DormPanel Agent Bridge");
    params
        .subject_alt_names
        .push(SanType::IpAddress(IpAddr::V4(std::net::Ipv4Addr::LOCALHOST)));
    params
        .subject_alt_names
        .push(SanType::DnsName("localhost".try_into()?));
    if let Some(lan_str) = lan {
        let ip: IpAddr = lan_str
            .trim()
            .parse()
            .with_context(|| format!("invalid LAN IP for TLS SAN: {lan_str}"))?;
        params.subject_alt_names.push(SanType::IpAddress(ip));
    }
    let key_pair = KeyPair::generate()?;
    let cert = params.self_signed(&key_pair)?;
    let pem_cert = cert.pem();
    let pem_key = key_pair.serialize_pem();
    let fingerprint = hex::encode(Sha256::digest(cert.der().as_ref()));

    fs::write(dir.join("tls.pem"), pem_cert.as_bytes())?;
    let key_path = dir.join("tls.key");
    fs::write(&key_path, pem_key.as_bytes())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&key_path, fs::Permissions::from_mode(0o600));
    }
    Ok(fingerprint)
}

pub fn cert_fingerprint(home: &Path, config: &BridgeConfig) -> Result<String> {
    let pem_path = tls_dir(home, config).join("tls.pem");
    let file = File::open(&pem_path)
        .with_context(|| format!("cannot open TLS cert {}", pem_path.display()))?;
    let mut reader = BufReader::new(file);
    let certs: Vec<CertificateDer<'static>> =
        rustls_pemfile::certs(&mut reader).collect::<std::result::Result<Vec<_>, _>>()?;
    let first = certs.first().context("no certificate found in tls.pem")?;
    Ok(hex::encode(Sha256::digest(first.as_ref())))
}

pub fn read_public_pem(home: &Path, config: &BridgeConfig) -> Result<String> {
    let pem_path = tls_dir(home, config).join("tls.pem");
    Ok(fs::read_to_string(pem_path)?)
}

pub fn build_rustls_config(home: &Path, config: &BridgeConfig) -> Result<Arc<ServerConfig>> {
    let dir = tls_dir(home, config);
    let cert_file = File::open(dir.join("tls.pem")).context("cannot open tls.pem")?;
    let key_file = File::open(dir.join("tls.key")).context("cannot open tls.key")?;

    let mut cert_reader = BufReader::new(cert_file);
    let certs: Vec<CertificateDer<'static>> =
        rustls_pemfile::certs(&mut cert_reader).collect::<std::result::Result<Vec<_>, _>>()?;
    if certs.is_empty() {
        bail!("tls.pem contains no certificates");
    }

    let mut key_reader = BufReader::new(key_file);
    let key: PrivateKeyDer<'static> = rustls_pemfile::private_key(&mut key_reader)?
        .context("tls.key contains no private key")?;

    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let server_config = ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_no_client_auth()
        .with_single_cert(certs, key)?;
    Ok(Arc::new(server_config))
}
