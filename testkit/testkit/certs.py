"""Throwaway CA, server and client certificates, written at start-up."""

import datetime
import ipaddress
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID


def _name(common_name):
    return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])


def _issue(common_name, key, issuer_name, issuer_key, ca=False, usage=None, san=None):
    now = datetime.datetime.now(datetime.timezone.utc)
    builder = (
        x509.CertificateBuilder()
        .subject_name(_name(common_name))
        .issuer_name(issuer_name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=30))
        .add_extension(x509.BasicConstraints(ca=ca, path_length=None), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(issuer_key.public_key()), critical=False)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True, key_encipherment=not ca, key_cert_sign=ca, crl_sign=ca,
                content_commitment=False, data_encipherment=False, key_agreement=False,
                encipher_only=False, decipher_only=False),
            critical=True)
    )
    if usage:
        builder = builder.add_extension(x509.ExtendedKeyUsage([usage]), critical=False)
    if san:
        builder = builder.add_extension(x509.SubjectAlternativeName(san), critical=False)
    return builder.sign(issuer_key, hashes.SHA256())


def generate(cert_dir):
    """Write ca.pem, server.{pem,key}, client.{pem,key}; keys are unencrypted PKCS#8."""
    out = Path(cert_dir)
    out.mkdir(parents=True, exist_ok=True)

    def write(name, data):
        path = out / name
        path.write_bytes(data)
        path.chmod(0o644)  # test containers run as other users

    def pem(cert):
        return cert.public_bytes(serialization.Encoding.PEM)

    ca_key, server_key, client_key = (rsa.generate_private_key(65537, 2048) for _ in range(3))
    ca_name = _name("testkit CA")
    write("ca.pem", pem(_issue("testkit CA", ca_key, ca_name, ca_key, ca=True)))
    san = [x509.DNSName("localhost"), x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]
    for name, key, usage, names in (
        ("server", server_key, ExtendedKeyUsageOID.SERVER_AUTH, san),
        ("client", client_key, ExtendedKeyUsageOID.CLIENT_AUTH, None),
    ):
        cert = _issue("localhost" if name == "server" else "testkit client",
                      key, ca_name, ca_key, usage=usage, san=names)
        write(f"{name}.pem", pem(cert))
        write(f"{name}.key", key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption()))
