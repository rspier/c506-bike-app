#!/usr/bin/env python3
"""
Standalone companion script to download Allystar AGNSS ephemeris data for the
Magene C506 so the Android app (C506 Bridge) can stay 100% offline (no INTERNET permission).

Endpoint & signing extracted from OnelapFit v1.9.4:
  GET https://api-fitness.rfsvr.com/api/v1/app/config/allystar_agnss/download
  Sign: MD5(encodedPath + "?" + sorted(nonce, timestamp, non-empty query params) + "key=" + API_KEY)

Supply ONELAP_API_KEY (and optional ONELAP_TOKEN / ONELAP_REGION) via environment variables.
No credentials are hardcoded in this repository.
"""

import argparse
import base64
import hashlib
import os
import secrets
import sys
import time
import urllib.parse
import urllib.request

AGNSS_URL = "https://api-fitness.rfsvr.com/api/v1/app/config/allystar_agnss/download"


def build_signed_url(params: dict[str, str], api_key: str) -> str:
    parsed = urllib.parse.urlsplit(AGNSS_URL)
    all_params = {k: v for k, v in params.items() if v}
    all_params["nonce"] = base64.b64encode(secrets.token_bytes(6)).decode("ascii")
    all_params["timestamp"] = str(int(time.time()))

    sorted_items = sorted(all_params.items(), key=lambda kv: kv[0])
    query_for_sign = "&".join(f"{k}={v}" for k, v in sorted_items)
    sign_input = f"{parsed.path}?{query_for_sign}key={api_key}"
    sign = hashlib.md5(sign_input.encode("utf-8")).hexdigest().lower()
    all_params["sign"] = sign

    encoded_query = urllib.parse.urlencode(all_params)
    return urllib.parse.urlunsplit((parsed.scheme, parsed.netloc, parsed.path, encoded_query, ""))


MAX_AGNSS_BYTES = 10 * 1024 * 1024


class _NoDowngradeRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if req.full_url.lower().startswith("https://") and newurl.lower().startswith("http://"):
            raise ValueError(f"Refusing insecure HTTPS -> HTTP redirect to {newurl}")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def main() -> int:
    ap = argparse.ArgumentParser(description="Fetch Magene C506 Allystar AGNSS ephemeris binary")
    ap.add_argument("--sn", default="", help="Device serial number")
    ap.add_argument("--model-id", default="309", help="Model ID (C506 = 309, C506SE = 344)")
    ap.add_argument("--manufacturer-id", default="100", help="Manufacturer ID")
    ap.add_argument("--hw-version", default="1", help="Hardware version")
    ap.add_argument("--fw-version", default="1.0", help="Firmware version")
    ap.add_argument("--device-name", default="C506", help="Device name")
    ap.add_argument("-o", "--out", default="c506_agnss.bin", help="Output filename")
    args = ap.parse_args()

    api_key = os.environ.get("ONELAP_API_KEY", "").strip()
    if not api_key:
        print("Error: set ONELAP_API_KEY environment variable (no keys are hardcoded).", file=sys.stderr)
        return 1

    params = {
        "manufacturerID": args.manufacturer_id,
        "manufacture_id": args.manufacturer_id,
        "modelID": args.model_id,
        "spu_id": args.model_id,
        "version": args.fw_version,
        "spu_version": args.fw_version,
        "hardwareVersion": args.hw_version,
        "spuConfigureCode": "0",
        "sn": args.sn,
        "deviceName": args.device_name,
    }

    url = build_signed_url(params, api_key)
    req = urllib.request.Request(url, method="GET")
    req.add_header("Accept", "application/octet-stream, */*")
    req.add_header("App-Name", "onelapfit")
    req.add_header("Platform", "44")
    if token := os.environ.get("ONELAP_TOKEN", "").strip():
        req.add_header("Authorization", token)
    if region := os.environ.get("ONELAP_REGION", "").strip():
        req.add_header("Onelap-Region", region)

    opener = urllib.request.build_opener(_NoDowngradeRedirectHandler())
    with opener.open(req, timeout=30) as resp:
        if resp.status != 200:
            print(f"Error: unexpected HTTP status {resp.status}", file=sys.stderr)
            return 1
        content_type = (resp.headers.get("Content-Type") or "").lower()
        if "json" in content_type or "html" in content_type or "text/" in content_type:
            print(f"Error: server returned non-binary Content-Type: {content_type}", file=sys.stderr)
            return 1
        data = resp.read(MAX_AGNSS_BYTES + 1)

    if not data:
        print("Error: received empty response body", file=sys.stderr)
        return 1
    if len(data) > MAX_AGNSS_BYTES:
        print(f"Error: response exceeds {MAX_AGNSS_BYTES} byte safety limit", file=sys.stderr)
        return 1
    head = data.lstrip()[:1]
    if head in (b"{", b"<"):
        print("Error: response looks like JSON/HTML error payload, refusing to save .bin", file=sys.stderr)
        return 1

    with open(args.out, "wb") as f:
        f.write(data)
    print(f"Saved {len(data)} bytes to {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
