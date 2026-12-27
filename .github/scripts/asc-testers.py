#!/usr/bin/env python3
"""Gives a build that was just uploaded to TestFlight to the testers, through the App Store Connect API: waits until
Apple has processed it, writes "What to Test", adds it to every external tester group of the app and sends it to
Apple's beta review (when it needs one). Without this step a build only reaches the testers once someone adds it to
the group by hand in App Store Connect.

usage: asc-testers.py <bundle id> <version (MARKETING_VERSION)> <build number> [<what to test>]
       asc-testers.py --status <bundle id>   (only lists the newest builds and where they are for the testers)
env: ASC_KEY_PATH, ASC_KEY_ID, ASC_ISSUER_ID
"""
import json, os, sys, time, urllib.error, urllib.parse, urllib.request
import jwt

API = "https://api.appstoreconnect.apple.com"
status_only = sys.argv[1] == "--status"
if status_only:
    sys.argv.pop(1)
bundle = sys.argv[1]
version, number = (sys.argv[2], sys.argv[3]) if not status_only else ("", "")
what = (sys.argv[4] if len(sys.argv) > 4 else "").strip()[:3900]
key = open(os.environ["ASC_KEY_PATH"]).read().strip()


def token():
    now = int(time.time())
    return jwt.encode({"iss": os.environ["ASC_ISSUER_ID"].strip(), "iat": now, "exp": now + 900, "aud": "appstoreconnect-v1"},
                      key, algorithm="ES256", headers={"kid": os.environ["ASC_KEY_ID"].strip(), "typ": "JWT"})


class ApiError(Exception):
    def __init__(self, code, text):
        super().__init__(f"{code} {text[:800]}")
        self.code = code


def call(method, path, body=None):
    req = urllib.request.Request(API + path, method=method, data=json.dumps(body).encode() if body else None,
                                 headers={"Authorization": "Bearer " + token(), "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req) as r:
            text = r.read().decode()
            return json.loads(text) if text else {}
    except urllib.error.HTTPError as e:
        raise ApiError(e.code, f"{method} {path}: {e.read().decode()}")


q = urllib.parse.quote
apps = call("GET", f"/v1/apps?filter[bundleId]={q(bundle)}&limit=5")["data"]
apps = [a for a in apps if a["attributes"].get("bundleId") == bundle]
if not apps:
    raise SystemExit(f"no app with the bundle id {bundle} in App Store Connect")
app = apps[0]["id"]

if status_only:
    in_group = {}
    for g in call("GET", f"/v1/apps/{app}/betaGroups?limit=200")["data"]:
        try:
            for gb in call("GET", f"/v1/betaGroups/{g['id']}/builds?limit=200")["data"]:
                in_group.setdefault(gb["id"], []).append(g["attributes"].get("name"))
        except ApiError as e:
            print("::warning::could not list the builds of group", g["attributes"].get("name"), e.code)
    for b in call("GET", f"/v1/builds?filter[app]={app}&sort=-uploadedDate&limit=6")["data"]:
        a = b["attributes"]
        d = call("GET", f"/v1/builds/{b['id']}/buildBetaDetail")["data"]["attributes"]
        groups = in_group.get(b["id"], [])
        print(f"build {a.get('version')} uploaded {a.get('uploadedDate')} | {a.get('processingState')} | "
              f"external: {d.get('externalBuildState')} | internal: {d.get('internalBuildState')} | groups: {groups}")
    sys.exit(0)

# Apple needs a few minutes (sometimes half an hour) before the build is listed and processed.
build, deadline = None, time.time() + 60 * 60
while True:
    found = call("GET", f"/v1/builds?filter[app]={app}&filter[version]={q(number)}"
                        f"&filter[preReleaseVersion.version]={q(version)}&limit=5")["data"]
    state = found[0]["attributes"].get("processingState") if found else "not listed yet"
    if found and state == "VALID":
        build = found[0]["id"]
        break
    if state in ("FAILED", "INVALID"):
        raise SystemExit(f"Apple could not process {version} ({number}): {state}")
    if time.time() > deadline:
        raise SystemExit(f"{version} ({number}) was still '{state}' after an hour")
    print(f"{version} ({number}): {state}, waiting", flush=True)
    time.sleep(30)
print(f"{version} ({number}) is processed")

if what:
    try:
        locs = call("GET", f"/v1/builds/{build}/betaBuildLocalizations?limit=50")["data"]
        if locs:
            for loc in locs:
                call("PATCH", f"/v1/betaBuildLocalizations/{loc['id']}",
                     {"data": {"type": "betaBuildLocalizations", "id": loc["id"], "attributes": {"whatsNew": what}}})
        else:
            call("POST", "/v1/betaBuildLocalizations", {"data": {"type": "betaBuildLocalizations",
                 "attributes": {"locale": "en-US", "whatsNew": what},
                 "relationships": {"build": {"data": {"type": "builds", "id": build}}}}})
        print("What to Test:", what)
    except ApiError as e:
        print("::warning::could not write What to Test:", e)

groups = [g for g in call("GET", f"/v1/apps/{app}/betaGroups?limit=200")["data"]
          if not g["attributes"].get("isInternalGroup")]
if not groups:
    raise SystemExit("the app has no external tester group in TestFlight")
call("POST", f"/v1/builds/{build}/relationships/betaGroups",
     {"data": [{"type": "betaGroups", "id": g["id"]} for g in groups]})
print("added to the tester groups:", ", ".join(g["attributes"].get("name", g["id"]) for g in groups))

# External testers only get a build after Apple's beta review. Later builds of an approved version usually pass
# it at once; a build that is already waiting, in review or approved needs nothing more.
detail = call("GET", f"/v1/builds/{build}/buildBetaDetail")["data"]["attributes"]
ext = detail.get("externalBuildState")
print("beta state:", ext)
if ext in ("READY_FOR_BETA_SUBMISSION", None):
    try:
        call("POST", "/v1/betaAppReviewSubmissions", {"data": {"type": "betaAppReviewSubmissions",
             "relationships": {"build": {"data": {"type": "builds", "id": build}}}}})
        print("sent to Apple's beta review: the testers get it once Apple has approved it")
    except ApiError as e:
        if e.code != 409:
            raise SystemExit(f"could not send it to beta review: {e}")
        # 409: Apple already has it (or another build of this version) in review.
        print("::warning::beta review not sent:", e)
else:
    print("no beta review needed now")
