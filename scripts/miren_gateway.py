"""Prepare the local DEMO proxy without storing a machine certificate in the image."""
import hashlib
from ipaddress import IPv4Address
import os
from pathlib import Path
import socket
import ssl


def default_gateway(routes):
    for line in routes.splitlines():
        fields = line.split()
        if len(fields) >= 8 and fields[1] == fields[7] == '00000000' and int(fields[3], 16) & 3 == 3:
            address = IPv4Address(bytes.fromhex(fields[2])[::-1])
            if address.is_private and not (address.is_loopback or address.is_link_local or address.is_reserved
                                           or address.is_unspecified):
                return str(address)
    raise ValueError('No private Miren gateway found')


def checked_pem(der, digest):
    if hashlib.sha256(der).hexdigest() != digest:
        raise ValueError('Miren ingress certificate changed. Verify the local public certificate before updating its pin.')
    return ssl.DER_cert_to_PEM_cert(der)


def ingress_cert(address, digest):
    # Read only the public leaf before trust is established. No requests or credentials here.
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    with socket.create_connection((address, 443), timeout=5) as sock:
        with context.wrap_socket(sock, server_hostname='localhost') as tls:
            return checked_pem(tls.getpeercert(binary_form=True), digest)


if __name__ == '__main__':
    gateway = default_gateway(Path('/proc/net/route').read_text())
    cert = ingress_cert(gateway, os.environ['QUANT_INGRESS_SHA256'])
    directory = Path('/tmp/quant-gateway')
    directory.mkdir(mode=0o700, exist_ok=True)
    (directory / 'ingress.crt').write_text(cert)
    template = Path(__file__).with_name('paired.conf').read_text()
    (directory / 'paired.conf').write_text(template.replace('@GATEWAY@', gateway))
