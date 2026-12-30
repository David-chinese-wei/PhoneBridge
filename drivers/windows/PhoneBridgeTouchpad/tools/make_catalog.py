#!/usr/bin/env python3
"""
Build and Authenticode-sign a Windows security catalog (.cat) for a driver package.
Python stdlib + asn1crypto + OpenSSL + osslsigncode. No Wine CAT/SIP APIs needed.

Why this tool exists:
  Wine's CryptCATCDFOpen (makecat CDF parser) and wintrust!CryptSIPCreateIndirectData are
  unimplemented stubs. A Windows driver .cat file is a standard PKCS#7 SignedData envelope
  whose encapsulated content type is MS_CTL_OBJID (1.3.6.1.4.1.311.10.1) and whose
  encapsulated content bytes are the DER encoding of the MsCtlContent catalog structure.

Post-build verification (all mandatory):
  1. `openssl cms -verify` verifies the PKCS#7 signature and recovers byte-identical eContent.
  2. `osslsigncode verify` verifies the catalog signature and signer certificate chain.
  3. Re-parsing the signed DER with our ASN.1 schema confirms every member filename has
     both SHA-256 and SHA-1 SPC_INDIRECT_DATA digests matching the actual package files.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

from asn1crypto import cms
from asn1crypto.core import (
    Any,
    Asn1Value,
    BMPString,
    Integer,
    ObjectIdentifier,
    OctetString,
    Sequence,
    SequenceOf,
    SetOf,
    UTCTime,
)

OID_MS_CTL = "1.3.6.1.4.1.311.10.1"
OID_MS_CATALOG_LIST = "1.3.6.1.4.1.311.12.1.1"
OID_CATALOG_VERSION_2 = "1.3.6.1.4.1.311.12.1.3"
OID_CAT_NAMEVALUE = "1.3.6.1.4.1.311.12.2.1"
OID_CAT_MEMBERINFO = "1.3.6.1.4.1.311.12.2.2"
OID_SPC_INDIRECT_DATA = "1.3.6.1.4.1.311.2.1.4"
OID_SPC_PE_IMAGE_DATA = "1.3.6.1.4.1.311.2.1.15"

# SIP GUIDs registered by Windows (WinTrust OID registry).
PE_SIP_GUID = "{C689AAB8-8E78-11D0-8C47-00C04FC295EE}"
FLAT_SIP_GUID = "{DE351A42-8E59-11D0-8C47-00C04FC295EE}"


class SpcAttributeTypeAndOptionalValue(Sequence):
    _fields = [
        ("type", ObjectIdentifier),
        ("value", Any, {"optional": True}),
    ]


class DigestInfo(Sequence):
    _fields = [
        ("digest_algorithm", cms.DigestAlgorithm),
        ("digest", OctetString),
    ]


class SpcIndirectDataContent(Sequence):
    _fields = [
        ("data", SpcAttributeTypeAndOptionalValue),
        ("message_digest", DigestInfo),
    ]


class CatalogAuthAttr(Sequence):
    _fields = [
        ("type", ObjectIdentifier),
        ("contents", Any, {"optional": True}),
    ]


class CatalogInfo(Sequence):
    _fields = [
        ("digest", OctetString),
        ("attributes", SetOf, {"spec": CatalogAuthAttr}),
    ]


class CatNameValueContent(Sequence):
    _fields = [
        ("tag", BMPString),
        ("flags", Integer),
        ("value", OctetString),
    ]


class MemberInfo(Sequence):
    _fields = [
        ("subguid", BMPString),
        ("certversion", Integer),
    ]


class MsCtlContent(Sequence):
    _fields = [
        ("type", SpcAttributeTypeAndOptionalValue),
        ("identifier", OctetString),
        ("time", UTCTime),
        ("version", SpcAttributeTypeAndOptionalValue),
        ("header_attributes", SequenceOf, {"spec": CatalogInfo}),
        ("filename", Any, {"optional": True}),
    ]


def pe_authenticode_hash(data: bytes, hash_name: str) -> bytes:
    """Compute the Authenticode PE image hash (excludes CheckSum and Security directory)."""
    e_lfanew = struct.unpack_from("<I", data, 0x3C)[0]
    opt = e_lfanew + 24
    magic = struct.unpack_from("<H", data, opt)[0]
    if magic not in (0x10B, 0x20B):
        raise ValueError("Unsupported PE optional header magic")
    cs_off = opt + 64
    dd_base = opt + (96 if magic == 0x10B else 112)
    cert_dir_off = dd_base + 32  # DataDirectory[IMAGE_DIRECTORY_ENTRY_SECURITY]
    cert_rva, cert_size = struct.unpack_from("<II", data, cert_dir_off)
    h = hashlib.new(hash_name)
    h.update(data[:cs_off])
    h.update(data[cs_off + 4:cert_dir_off])
    has_cert = cert_rva != 0 and cert_size != 0
    h.update(data[cert_dir_off + 8:(cert_rva if has_cert else len(data))])
    if has_cert:
        after = (cert_rva + cert_size + 7) & ~7
        if after < len(data):
            h.update(data[after:])
    return h.digest()


def file_hash(path: Path, hash_name: str) -> bytes:
    data = path.read_bytes()
    if data[:2] == b"MZ":
        return pe_authenticode_hash(data, hash_name)
    return hashlib.new(hash_name, data).digest()


def make_catalog_der(files: list[Path]) -> bytes:
    members = SequenceOf(spec=CatalogInfo)
    seed = "|".join(sorted(p.name.lower() for p in files)).encode("utf-8")
    catalog_id = hashlib.md5(b"PhoneBridge.Catalog." + seed).digest()

    for path in files:
        is_pe = path.read_bytes()[:2] == b"MZ"
        sub_guid = PE_SIP_GUID if is_pe else FLAT_SIP_GUID
        # Inf2Cat Version2 writes both a SHA-256 and a SHA-1 member entry per file.
        for hash_name in ("sha256", "sha1"):
            digest = file_hash(path, hash_name)
            name_attr = CatalogAuthAttr({
                "type": ObjectIdentifier(value=OID_CAT_NAMEVALUE),
                "contents": SetOf(spec=Asn1Value, value=[CatNameValueContent({
                    "tag": BMPString(value=path.name),
                    "flags": Integer(value=0),
                    "value": OctetString(value=path.name.encode("utf-16-le")),
                })]),
            })
            info_attr = CatalogAuthAttr({
                "type": ObjectIdentifier(value=OID_CAT_MEMBERINFO),
                "contents": SetOf(spec=Asn1Value, value=[MemberInfo({
                    "subguid": BMPString(value=sub_guid),
                    "certversion": Integer(value=1),
                })]),
            })
            idc = SpcIndirectDataContent({
                "data": SpcAttributeTypeAndOptionalValue({
                    "type": ObjectIdentifier(value=OID_SPC_PE_IMAGE_DATA),
                }),
                "message_digest": DigestInfo({
                    "digest_algorithm": cms.DigestAlgorithm({"algorithm": hash_name}),
                    "digest": OctetString(value=digest),
                }),
            })
            digest_attr = CatalogAuthAttr({
                "type": ObjectIdentifier(value=OID_SPC_INDIRECT_DATA),
                "contents": SetOf(spec=Asn1Value, value=[idc]),
            })
            member = CatalogInfo({
                "digest": OctetString(value=digest),
                "attributes": SetOf(
                    value=[digest_attr, name_attr, info_attr],
                    spec=CatalogAuthAttr,
                ),
            })
            members.append(member)

    now = datetime.datetime.now(datetime.timezone.utc).strftime("%y%m%d%H%M%SZ")
    content = MsCtlContent({
        "type": SpcAttributeTypeAndOptionalValue({
            "type": ObjectIdentifier(value=OID_MS_CATALOG_LIST),
            "value": Integer(value=1),
        }),
        "identifier": OctetString(value=catalog_id),
        "time": UTCTime(value=now),
        "version": SpcAttributeTypeAndOptionalValue({
            "type": ObjectIdentifier(value=OID_CATALOG_VERSION_2),
            "value": Integer(value=2),
        }),
        "header_attributes": members,
    })
    return content.dump()


def run_checked(cmd: list[str]) -> subprocess.CompletedProcess:
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError(f"Command failed ({p.returncode}): {' '.join(cmd)}\n{p.stdout}\n{p.stderr}")
    return p


def _iter_set_elements(set_der: bytes) -> list[bytes]:
    """Extract DER elements from a DER SET (tag 0x31)."""
    def read_len(buf: bytes, pos: int) -> tuple[int, int]:
        first = buf[pos]
        pos += 1
        if first & 0x80 == 0:
            return first, pos
        n = first & 0x7F
        return int.from_bytes(buf[pos:pos + n], "big"), pos + n

    if not set_der or set_der[0] != 0x31:
        raise RuntimeError("Attribute contents is not a SET tag")
    length, pos = read_len(set_der, 1)
    end = pos + length
    out = []
    while pos < end:
        start = pos
        pos += 1
        elen, hlen_end = read_len(set_der, pos)
        pos = hlen_end + elen
        out.append(set_der[start:pos])
    return out


def verify_catalog_content(cat_der: bytes, files: list[Path]) -> None:
    """Independently decode signed .cat DER and verify every member name + digest."""
    # Outer PKCS#7 ContentInfo -> SignedData -> encapContentInfo -> eContent [0] EXPLICIT OCTET STRING.
    p7 = cms.ContentInfo.load(cat_der, strict=True)
    if p7["content_type"].native != "signed_data":
        raise RuntimeError("Catalog envelope is not PKCS#7 signed_data")
    sd = p7["content"]
    ec = sd["encap_content_info"]
    if ec["content_type"].native != OID_MS_CTL:
        raise RuntimeError("Encapsulated content type is not MS_CTL_OBJID")
    parsed = MsCtlContent.load(ec["content"].native, strict=True)
    if parsed["type"]["type"].native != OID_MS_CATALOG_LIST:
        raise RuntimeError("Catalog type OID is not MS_CATALOG_LIST")

    found: dict[str, dict[str, bytes]] = {}
    for entry in parsed["header_attributes"]:
        cur_name = None
        alg_map: dict[str, bytes] = {}
        for attr in entry["attributes"]:
            oid = attr["type"].native
            raw_set = attr["contents"]
            if not raw_set:
                continue
            for item_bytes in _iter_set_elements(raw_set.dump()):
                if oid == OID_CAT_NAMEVALUE:
                    nv = CatNameValueContent.load(item_bytes, strict=True)
                    cur_name = nv["value"].native.decode("utf-16-le").rstrip("\x00")
                elif oid == OID_SPC_INDIRECT_DATA:
                    idc = SpcIndirectDataContent.load(item_bytes, strict=True)
                    alg = idc["message_digest"]["digest_algorithm"]["algorithm"].native
                    alg_map[alg] = idc["message_digest"]["digest"].native
        if cur_name is not None:
            found.setdefault(cur_name, {}).update(alg_map)

    for f in files:
        alg_map = found.get(f.name)
        if not alg_map:
            raise RuntimeError(f"Member {f.name} not found in signed catalog")
        for hash_name in ("sha256", "sha1"):
            expected = file_hash(f, hash_name)
            actual = alg_map.get(hash_name)
            if actual != expected:
                raise RuntimeError(f"{f.name} {hash_name} catalog digest mismatch")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("files", nargs="+", type=Path, help="Package member files (INF, DLL, ...)")
    ap.add_argument("--cert", required=True, type=Path, help="Signing certificate PEM")
    ap.add_argument("--key", required=True, type=Path, help="Signing private key PEM")
    ap.add_argument("--out", required=True, type=Path, help="Output .cat path")
    args = ap.parse_args()

    files = [f.resolve() for f in args.files]
    for f in files:
        if not f.is_file():
            ap.error(f"Member file not found: {f}")

    der_body = make_catalog_der(files)
    args.out.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="pbcat-") as tmp:
        tmp_path = Path(tmp)
        content_path = tmp_path / "content.der"
        signed_path = tmp_path / "signed.der"
        verify_out = tmp_path / "recovered.der"
        content_path.write_bytes(der_body)
        run_checked([
            "openssl", "cms", "-sign",
            "-nodetach", "-binary", "-inform", "DER", "-outform", "DER",
            "-in", str(content_path), "-out", str(signed_path),
            "-signer", str(args.cert.resolve()),
            "-inkey", str(args.key.resolve()),
            "-md", "sha256", "-econtent_type", OID_MS_CTL,
        ])
        run_checked([
            "openssl", "cms", "-verify",
            "-binary", "-inform", "DER",
            "-in", str(signed_path), "-noverify", "-out", str(verify_out),
        ])
        if verify_out.read_bytes() != der_body:
            raise RuntimeError("Recovered catalog content does not match input DER")
        signed_bytes = signed_path.read_bytes()

    args.out.write_bytes(signed_bytes)

    run_checked(["osslsigncode", "verify", "-CAfile", str(args.cert.resolve()), "-in", str(args.out)])
    verify_catalog_content(args.out.read_bytes(), files)
    print(f"[make_catalog] OK: {args.out} signed and all {len(files)} members (SHA-256+SHA-1) verified.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
