use std::net::IpAddr;

#[derive(Debug, Clone)]
pub struct LanCandidate {
    pub ip: String,
    pub interface: String,
    pub is_virtual: bool,
}

/// Detect local private IPv4 addresses, sorting real WLAN/Ethernet adapters ahead of virtual adapters.
pub fn detect_lan_ips() -> Vec<LanCandidate> {
    let Ok(ifaces) = if_addrs::get_if_addrs() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for iface in ifaces {
        let IpAddr::V4(v4) = iface.ip() else { continue };
        if v4.is_loopback() || v4.is_link_local() || v4.is_unspecified() {
            continue;
        }
        let ip_str = v4.to_string();
        if !seen.insert(ip_str.clone()) {
            continue;
        }
        let lower = iface.name.to_lowercase();
        let is_virtual = lower.contains("vmware")
            || lower.contains("vmnet")
            || lower.contains("virtual")
            || lower.contains("vethernet")
            || lower.contains("hyper-v")
            || lower.contains("wsl")
            || lower.contains("docker")
            || lower.contains("tailscale")
            || lower.contains("loopback");
        out.push(LanCandidate {
            ip: ip_str,
            interface: iface.name,
            is_virtual,
        });
    }
    out.sort_by(|a, b| {
        a.is_virtual
            .cmp(&b.is_virtual)
            .then_with(|| a.ip.cmp(&b.ip))
    });
    out
}
