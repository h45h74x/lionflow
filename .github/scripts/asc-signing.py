#!/usr/bin/env python3
"""Makes what the TestFlight build is signed with, through the App Store Connect API: an Apple Distribution
certificate (with a new private key, made here) and an App Store profile for each of the app's identifiers.

Nothing is kept between runs: each run makes a new certificate and revokes the distribution certificates before it.
Revoking a distribution certificate doesn't touch builds already on TestFlight or the App Store.

usage: asc-signing.py <out dir> <bundle id> [<bundle id> ...]
env: ASC_KEY_PATH, ASC_KEY_ID, ASC_ISSUER_ID
writes: <out dir>/dist.key, dist.cer, profiles/<bundle id>.mobileprovision, profiles.plist (bundle id -> profile name)
"""
import base64, json, os, subprocess, sys, time, urllib.error, urllib.request
import jwt

API = "https://api.appstoreconnect.apple.com"
out, ids = sys.argv[1], sys.argv[2:]
key = open(os.environ["ASC_KEY_PATH"]).read().strip()


def token():
    now = int(time.time())
    return jwt.encode({"iss": os.environ["ASC_ISSUER_ID"].strip(), "iat": now, "exp": now + 900, "aud": "appstoreconnect-v1"},
                      key, algorithm="ES256", headers={"kid": os.environ["ASC_KEY_ID"].strip(), "typ": "JWT"})


def call(method, path, body=None):
    req = urllib.request.Request(API + path, method=method, data=json.dumps(body).encode() if body else None,
                                 headers={"Authorization": "Bearer " + token(), "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req) as r:
            text = r.read().decode()
            return json.loads(text) if text else {}
    except urllib.error.HTTPError as e:
        raise SystemExit(f"{method} {path}: {e.code} {e.read().decode()[:600]}")


os.makedirs(out + "/profiles", exist_ok=True)

# Earlier runs' certificates go first: there is room for only a few distribution certificates, and Apple names
# them after the account holder, so they can't be told apart from others. The team signs only here (Xcode's own
# cloud-managed certificates are not listed, and are not touched).
for c in call("GET", "/v1/certificates?filter[certificateType]=DISTRIBUTION,IOS_DISTRIBUTION&limit=200")["data"]:
    a = c["attributes"]
    print("revoking an earlier distribution certificate", a.get("serialNumber"))
    call("DELETE", "/v1/certificates/" + c["id"])

subprocess.run(["openssl", "genrsa", "-out", out + "/dist.key", "2048"], check=True, capture_output=True)
csr = subprocess.run(["openssl", "req", "-new", "-key", out + "/dist.key", "-subj", "/CN=LionFlow CI/O=LionFlow/C=NO"],
                     check=True, capture_output=True, text=True).stdout
cert = call("POST", "/v1/certificates", {"data": {"type": "certificates", "attributes": {
    "certificateType": "DISTRIBUTION", "csrContent": csr}}})["data"]
open(out + "/dist.cer", "wb").write(base64.b64decode(cert["attributes"]["certificateContent"]))
print("made certificate", cert["attributes"].get("displayName") or cert["attributes"].get("name"))

bundles = {b["attributes"]["identifier"]: b["id"] for b in call("GET", "/v1/bundleIds?limit=200")["data"]}
names = {}
for bid in ids:
    if bid not in bundles:
        raise SystemExit(f"{bid} is not registered under Identifiers")
    name = f"LionFlow CI {bid}"
    for p in call("GET", f"/v1/profiles?filter[name]={urllib.request.quote(name)}&limit=50")["data"]:
        call("DELETE", "/v1/profiles/" + p["id"])
    prof = call("POST", "/v1/profiles", {"data": {"type": "profiles", "attributes": {"name": name, "profileType": "IOS_APP_STORE"},
        "relationships": {"bundleId": {"data": {"type": "bundleIds", "id": bundles[bid]}},
                          "certificates": {"data": [{"type": "certificates", "id": cert["id"]}]}}}})["data"]
    open(f"{out}/profiles/{bid}.mobileprovision", "wb").write(base64.b64decode(prof["attributes"]["profileContent"]))
    names[bid] = name
    caps = [c["attributes"].get("capabilityType") for c in call("GET", f"/v1/bundleIds/{bundles[bid]}/bundleIdCapabilities")["data"]]
    plist = subprocess.run(["openssl", "smime", "-inform", "der", "-verify", "-noverify", "-in", f"{out}/profiles/{bid}.mobileprovision"],
                           capture_output=True, text=True).stdout
    groups = plist.split("com.apple.security.application-groups")[1].split("</array>")[0] if "application-groups" in plist else ""
    groups = [g.split("</string>")[0] for g in groups.split("<string>")[1:]]
    print("made profile", name, "| capabilities:", caps, "| app groups:", groups or "none")

with open(out + "/profiles.plist", "w") as f:
    f.write('<?xml version="1.0" encoding="UTF-8"?>\n<plist version="1.0"><dict>\n')
    for bid, name in names.items():
        f.write(f"  <key>{bid}</key><string>{name}</string>\n")
    f.write("</dict></plist>\n")
