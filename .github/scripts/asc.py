#!/usr/bin/env python3
"""Small App Store Connect API helper for .github/workflows/ios-release.yml.

Standard library only, plus the `openssl` command for the ES256 signature, so it runs on the
Linux and Mac runners without installing anything.

Reads the key from ASC_KEY_ID, ASC_ISSUER_ID and ASC_KEY_PATH (the .p8 file).

  asc.py check BUNDLE_ID [--require-app]        the key works; the app exists in App Store Connect
  asc.py notes BUNDLE_ID VERSION BUILD FILE     sets the TestFlight "What to Test" text
  asc.py cert-ids                               lists every certificate id (to prove none changed)
  asc.py create-cert CSR OUT                    makes one development certificate (run once, by hand)
  asc.py ensure-ids "ID=Name=CAP,CAP" ...       registers missing bundle ids and turns capabilities on
  asc.py notary-wait ID [--name F] [--budget-minutes N]
                                                Apple's verdict on one notarisation (0 minutes: ask once)
  asc.py notary-verify ID --file F              Apple's report on an accepted one is for exactly this file
"""

import argparse
import base64
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

API = "https://api.appstoreconnect.apple.com"
NOTARY = "https://appstoreconnect.apple.com/notary/v2/submissions"


def fail(message):
    print(f"::error::{message}")
    sys.exit(1)


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def der_to_raw(der):
    """openssl gives an ECDSA signature as DER; a JWT wants r and s as two 32-byte numbers."""
    if der[0] != 0x30:
        raise ValueError("not a DER signature")
    i = 3 if der[1] & 0x80 else 2
    parts = []
    for _ in range(2):
        if der[i] != 0x02:
            raise ValueError("not a DER integer")
        length = der[i + 1]
        value = der[i + 2:i + 2 + length].lstrip(b"\0")
        parts.append(value.rjust(32, b"\0"))
        i += 2 + length
    return b"".join(parts)


def token():
    key_id = os.environ["ASC_KEY_ID"]
    issuer = os.environ["ASC_ISSUER_ID"]
    key_path = os.environ["ASC_KEY_PATH"]
    now = int(time.time())
    header = b64url(json.dumps({"alg": "ES256", "kid": key_id, "typ": "JWT"}).encode())
    # Apple refuses tokens that live longer than 20 minutes.
    payload = b64url(json.dumps({"iss": issuer, "iat": now, "exp": now + 900, "aud": "appstoreconnect-v1"}).encode())
    signing_input = f"{header}.{payload}".encode()
    result = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key_path], input=signing_input, capture_output=True)
    if result.returncode != 0:
        fail("Couldn't sign with the App Store Connect key. Is ASC_KEY_P8_BASE64 the base64 of the whole .p8 file?")
    return f"{header}.{payload}.{b64url(der_to_raw(result.stdout))}"


def call(method, path, body=None, query=None):
    url = path if path.startswith("http") else API + path
    if query:
        url += "?" + urllib.parse.urlencode(query)
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Authorization", f"Bearer {token()}")
    if data is not None:
        request.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            raw = response.read()
            return json.loads(raw) if raw else {}
    except urllib.error.HTTPError as error:
        details = error.read().decode(errors="replace")
        try:
            details = "; ".join(e.get("detail") or e.get("title", "") for e in json.loads(details)["errors"])
        except (ValueError, KeyError, TypeError):
            pass
        if error.code == 401:
            fail("App Store Connect refused the key (401). Check that ASC_KEY_ID, ASC_ISSUER_ID and "
                 "ASC_KEY_P8_BASE64 all come from the same key, and that the key hasn't been revoked.")
        if error.code == 403:
            fail(f"App Store Connect says the key may not do this (403): {details}. The key needs the Admin role.")
        fail(f"App Store Connect {method} {path} failed ({error.code}): {details}")


def find_app(bundle_id):
    apps = call("GET", "/v1/apps", query={"filter[bundleId]": bundle_id, "fields[apps]": "bundleId,name"})["data"]
    # filter[bundleId] also matches longer ids that start the same, so check it exactly.
    return next((app for app in apps if app["attributes"]["bundleId"] == bundle_id), None)


def check(args):
    app = find_app(args.bundle_id)
    if app:
        print(f"The key works, and App Store Connect has {args.bundle_id} as \"{app['attributes']['name']}\".")
    elif args.require_app:
        fail(f"The key works, but App Store Connect has no app for {args.bundle_id}. Create it once in "
             "App Store Connect (Apps, +, New App, bundle id dev.wildware.agents), then run this again.")
    else:
        print(f"::warning::The key works, but App Store Connect has no app for {args.bundle_id} yet. "
              "Building is fine; uploading needs it.")


def notes(args):
    with open(args.notes_file, encoding="utf-8") as f:
        text = f.read().strip()
    # App Store Connect refuses characters outside the Basic Multilingual Plane (emoji) in whatsNew.
    text = "".join(c for c in text if ord(c) <= 0xFFFF and c != "\ufe0f").strip()
    if not text:
        print("No notes given; leaving What to Test alone.")
        return
    app = find_app(args.bundle_id) or fail(f"No app for {args.bundle_id} in App Store Connect.")
    deadline = time.time() + args.wait_minutes * 60
    build = None
    # A build shows up in the API a few minutes after the upload, while Apple still processes it.
    while True:
        found = call("GET", "/v1/builds", query={
            "filter[app]": app["id"],
            "filter[version]": args.build,
            "filter[preReleaseVersion.version]": args.version,
            "limit": "1",
        })["data"]
        if found:
            build = found[0]
            break
        if time.time() > deadline:
            fail(f"Build {args.version} ({args.build}) didn't show up in App Store Connect within "
                 f"{args.wait_minutes} minutes. It may still be processing; set What to Test by hand.")
        print(f"Waiting for build {args.version} ({args.build}) to show up…")
        time.sleep(30)

    localizations = call("GET", f"/v1/builds/{build['id']}/betaBuildLocalizations")["data"]
    existing = next((l for l in localizations if l["attributes"].get("locale") == "en-US"), None)
    existing = existing or (localizations[0] if localizations else None)
    if existing:
        call("PATCH", f"/v1/betaBuildLocalizations/{existing['id']}", body={"data": {
            "type": "betaBuildLocalizations", "id": existing["id"], "attributes": {"whatsNew": text}}})
    else:
        call("POST", "/v1/betaBuildLocalizations", body={"data": {
            "type": "betaBuildLocalizations",
            "attributes": {"locale": "en-US", "whatsNew": text},
            "relationships": {"build": {"data": {"type": "builds", "id": build["id"]}}}}})
    print(f"Set What to Test on build {args.version} ({args.build}).")


def cert_ids(args):
    """Prints every certificate id in the account, one per line, sorted, so a run can prove it
    neither made nor revoked one."""
    ids, url, query = [], "/v1/certificates", {"limit": "200", "fields[certificates]": "name"}
    while url:
        page = call("GET", url, query=query)
        ids += [cert["id"] for cert in page["data"]]
        url = page.get("links", {}).get("next")
        query = None
    print("\n".join(sorted(ids)))


def create_cert(args):
    """Asks Apple for one Apple Development certificate for this CSR and writes it to OUT (DER).
    Run once, by hand, to make the long-lived signing certificate; the release never calls it."""
    csr = open(args.csr).read()
    body = "".join(l for l in csr.splitlines() if "CERTIFICATE REQUEST" not in l)
    made = call("POST", "/v1/certificates", body={"data": {"type": "certificates", "attributes": {
        "certificateType": "DEVELOPMENT", "csrContent": body}}})["data"]
    open(args.out, "wb").write(base64.b64decode(made["attributes"]["certificateContent"]))
    print(f"Made {made['attributes'].get('name')} (id {made['id']}), "
          f"expires {made['attributes'].get('expirationDate')}.")


def ensure_ids(args):
    """Registers each bundle id if it's missing and turns on the capabilities it lists. Safe to run
    again: it only adds what isn't there, and never renames or removes anything."""
    for spec in args.specs:
        try:
            identifier, name, caps = spec.split("=")
        except ValueError:
            fail(f"Bad spec '{spec}': expected ID=Name=CAPABILITY,CAPABILITY.")
        wanted = [c for c in caps.split(",") if c]
        found = call("GET", "/v1/bundleIds", query={
            "filter[identifier]": identifier, "fields[bundleIds]": "identifier,name,platform", "limit": "200"})["data"]
        # filter[identifier] also matches ids that only start the same, so check it exactly.
        bundle = next((b for b in found if b["attributes"]["identifier"] == identifier), None)
        if bundle:
            print(f"{identifier}: registered as \"{bundle['attributes']['name']}\".")
        else:
            bundle = call("POST", "/v1/bundleIds", body={"data": {
                "type": "bundleIds",
                "attributes": {"identifier": identifier, "name": name, "platform": "IOS"}}})["data"]
            print(f"{identifier}: registered it as \"{name}\".")
        have = {c["attributes"]["capabilityType"]
                for c in call("GET", f"/v1/bundleIds/{bundle['id']}/bundleIdCapabilities")["data"]}
        for capability in wanted:
            if capability in have:
                continue
            call("POST", "/v1/bundleIdCapabilities", body={"data": {
                "type": "bundleIdCapabilities",
                "attributes": {"capabilityType": capability},
                "relationships": {"bundleId": {"data": {"type": "bundleIds", "id": bundle["id"]}}}}})
            print(f"{identifier}: turned on {capability}.")
        print(f"{identifier}: has {', '.join(sorted(have | set(wanted))) or 'no capabilities'}.")


def notary_get(url, auth=True):
    """One GET to the Notary API: (HTTP status, JSON body or None). No answer at all is status 0."""
    request = urllib.request.Request(url)
    if auth:
        request.add_header("Authorization", f"Bearer {token()}")
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as error:
        return error.code, None
    except (urllib.error.URLError, OSError, ValueError):
        return 0, None


def fetch_notary_log(submission, get):
    """Apple's own report on a decided submission (a dict), or None when it can't be fetched."""
    status, body = get(f"{NOTARY}/{submission}/logs")
    try:
        log_url = body["data"]["attributes"]["developerLogUrl"]
    except (TypeError, KeyError):
        return None
    # A short-lived link that needs no key: fetched, never printed.
    status, log = get(log_url, auth=False)
    return log if status == 200 and isinstance(log, dict) else None


def write_output(name, value):
    path = os.environ.get("GITHUB_OUTPUT")
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(f"{name}={value}\n")


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def notary_wait(submission, name, budget_minutes, get=notary_get, sleep=time.sleep, clock=time.monotonic):
    """Asks Apple about one notarisation until it's decided or the budget runs out (0: ask once).

    [name], when given, is the file that should have been submitted: Apple's answer must name it.
    Sets the step output status: accepted (and prints Apple's report), pending (still checking at
    the end of the budget), or rejected (prints the report, then fails). Asks every half minute at
    first, then every three."""
    start = clock()
    troubles = 0
    while True:
        waited = clock() - start
        status, body = get(f"{NOTARY}/{submission}")
        if status == 200:
            troubles = 0
            try:
                attributes = body["data"]["attributes"]
                state = attributes["status"]
            except (TypeError, KeyError):
                state, attributes = None, {}
            submitted = attributes.get("name")
            if name and submitted not in (None, name):
                fail(f"Submission {submission} is for {submitted}, not {name}. Wrong submission id?")
            what = submitted or name or "the file"
            sent = attributes.get("createdDate", "at an unknown time")
            if state == "Accepted":
                log = fetch_notary_log(submission, get)
                print(f"Apple notarised {what} (submission {submission}, sent {sent}). Its report:")
                print(json.dumps(log, indent=2) if log else "(Apple's report couldn't be fetched.)")
                write_output("status", "accepted")
                return
            if state in ("Invalid", "Rejected"):
                log = fetch_notary_log(submission, get)
                print(f"Apple refused {what} (submission {submission}, sent {sent}: {state}). Its report:")
                print(json.dumps(log, indent=2) if log else f"(Couldn't fetch it: `xcrun notarytool log {submission}` shows it.)")
                write_output("status", "rejected")
                fail(f"Apple refused to notarise {what} ({state}). The report above says why.")
            print(f"{int(waited // 60)} min: Apple says {state or 'something unexpected'} about {what} (sent {sent}).")
        elif status == 401:
            fail("Apple refused the key (401). Check that ASC_KEY_ID, ASC_ISSUER_ID and ASC_KEY_P8_BASE64 "
                 "all come from the same key, and that the key hasn't been revoked.")
        elif status == 403:
            fail("Apple says this key may not see notarisations (403). The key needs the Developer role or higher.")
        else:
            # A 404 can mean the submission isn't visible yet; 0, 429 and 5xx are passing trouble.
            troubles += 1
            print(f"::warning::Apple didn't answer properly (HTTP {status}).")
            if troubles >= 10:
                fail(f"Apple answered HTTP {status} ten times running for submission {submission}.")
        pause = 30 if waited < 20 * 60 else 180
        if waited + pause > budget_minutes * 60:
            if troubles:
                fail(f"Apple didn't answer properly (HTTP {status}) about submission {submission}. Try again later.")
            print(f"::notice::Apple is still checking {what}.")
            write_output("status", "pending")
            return
        sleep(pause)


def notary_verify(submission, file, get=notary_get):
    """Fails unless Apple's report on an accepted submission is for this exact file (its SHA-256),
    so nothing but the file Apple checked is ever published as notarised."""
    name = os.path.basename(file)
    status, body = get(f"{NOTARY}/{submission}")
    try:
        attributes = body["data"]["attributes"]
    except (TypeError, KeyError):
        fail(f"Couldn't ask Apple about submission {submission} (HTTP {status}).")
    if attributes.get("status") != "Accepted":
        fail(f"Submission {submission} isn't accepted (Apple says {attributes.get('status')}).")
    if attributes.get("name") not in (None, name):
        fail(f"Submission {submission} is for {attributes.get('name')}, not {name}.")
    log = fetch_notary_log(submission, get)
    said = (log or {}).get("sha256")
    have = sha256_of(file)
    if not said:
        fail(f"Apple's report on submission {submission} has no SHA-256, so it can't be matched to {name}. Try again later.")
    if said.lower() != have:
        fail(f"Apple notarised a different file (SHA-256 {said}), not this {name} ({have}).")
    print(f"Apple's report has this {name}'s exact SHA-256 ({have}).")


def check_submission_id(submission):
    if not re.fullmatch(r"[0-9a-fA-F-]{36}", submission):
        fail(f"'{submission}' doesn't look like a notarisation submission id.")


def notary_wait_command(args):
    check_submission_id(args.submission)
    notary_wait(args.submission, args.name, args.budget_minutes)


def notary_verify_command(args):
    check_submission_id(args.submission)
    notary_verify(args.submission, args.file)


def main():
    for name in ("ASC_KEY_ID", "ASC_ISSUER_ID", "ASC_KEY_PATH"):
        if not os.environ.get(name):
            fail(f"{name} is not set.")
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("check")
    p.add_argument("bundle_id")
    p.add_argument("--require-app", action="store_true")
    p.set_defaults(run=check)
    p = commands.add_parser("notes")
    p.add_argument("bundle_id")
    p.add_argument("version")
    p.add_argument("build")
    p.add_argument("notes_file")
    p.add_argument("--wait-minutes", type=int, default=20)
    p.set_defaults(run=notes)
    p = commands.add_parser("cert-ids")
    p.set_defaults(run=cert_ids)
    p = commands.add_parser("create-cert")
    p.add_argument("csr")
    p.add_argument("out")
    p.set_defaults(run=create_cert)
    p = commands.add_parser("ensure-ids")
    p.add_argument("specs", nargs="+")
    p.set_defaults(run=ensure_ids)
    p = commands.add_parser("notary-wait")
    p.add_argument("submission")
    p.add_argument("--name", help="the file's name: Apple's answer must be about it")
    p.add_argument("--budget-minutes", type=int, default=0, help="how long to keep asking; 0 asks once")
    p.set_defaults(run=notary_wait_command)
    p = commands.add_parser("notary-verify")
    p.add_argument("submission")
    p.add_argument("--file", required=True, help="the file to publish: Apple's report must carry its SHA-256")
    p.set_defaults(run=notary_verify_command)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
