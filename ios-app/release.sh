#!/bin/bash
set -euo pipefail
[[ "$BUILD_NUMBER" =~ ^[1-9][0-9]*$ && "$TEAM" =~ ^[A-Z0-9]{10}$ ]]
: "${ASC_KEY:?}" "${KEY_ID:?}" "${ISSUER:?}"
umask 077
key=$(mktemp "$RUNNER_TEMP/key.XXXXXX")
trap 'rm -f "$key"' EXIT
printf '%s' "$ASC_KEY" | base64 -D > "$key"
unset ASC_KEY
auth=(-allowProvisioningUpdates -authenticationKeyPath "$key" -authenticationKeyID "$KEY_ID" -authenticationKeyIssuerID "$ISSUER")
xcodebuild -project DormPanel.xcodeproj -scheme DormPanel -configuration Release \
  -destination generic/platform=iOS -archivePath "$PWD/Candidate.xcarchive" \
  DEVELOPMENT_TEAM="$TEAM" CODE_SIGN_STYLE=Automatic CURRENT_PROJECT_VERSION="$BUILD_NUMBER" "${auth[@]}" archive
python3 verify-bundle.py Candidate.xcarchive/Products/Applications/DormPanel.app "$BUILD_NUMBER"
options="$RUNNER_TEMP/options.plist"
plutil -create xml1 "$options"
plutil -insert method -string app-store-connect "$options"
plutil -insert signingStyle -string automatic "$options"
plutil -insert teamID -string "$TEAM" "$options"
plutil -insert manageAppVersionAndBuildNumber -bool NO "$options"
plutil -insert testFlightInternalTestingOnly -bool YES "$options"
export_args=(-exportArchive -archivePath "$PWD/Candidate.xcarchive" -exportOptionsPlist "$options")
xcodebuild "${export_args[@]}" -exportPath "$PWD/export" "${auth[@]}"
{ git rev-parse HEAD; xcodebuild -version; echo "Build $BUILD_NUMBER"; shasum -a 256 export/*.ipa; } > export/candidate.txt
if [[ "$UPLOAD" == true ]]; then
  plutil -insert destination -string upload "$options"
  xcodebuild "${export_args[@]}" -exportPath "$RUNNER_TEMP/upload" "${auth[@]}"
fi
