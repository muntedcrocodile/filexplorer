# SPDX-License-Identifier: AGPL-3.0-or-later
# Go SFTP servers, for behaviour OpenSSH does not have. Multi-architecture digests.
FROM drakkan/sftpgo:v2.6.6-distroless-slim@sha256:a4812161a2a9c3335cc5c7a181156048820bfe92b9d436628aa82cf0632b17b9 AS sftpgo
FROM rclone/rclone:1.71.2@sha256:3103526c506266a9ecdf064efe99bf3677d92ef6407af124d8c56b4f49cbaa51 AS rclone
# Official Debian 12.9 multi-architecture manifest, not a moving tag.
FROM debian:12.9-slim@sha256:12c396bd585df7ec21d5679bb6a83d4878bc4415ce926c9e5ea6426d23c60bdc
# Immutable repository timestamp pins the complete transitive package set.
RUN rm -f /etc/apt/sources.list.d/debian.sources && \
    printf '%s\n' \
      'deb [check-valid-until=no] http://snapshot.debian.org/archive/debian/20250224T000000Z bookworm main' \
      'deb [check-valid-until=no] http://snapshot.debian.org/archive/debian-security/20250224T000000Z bookworm-security main' \
      > /etc/apt/sources.list && \
    printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d && chmod +x /usr/sbin/policy-rc.d && \
    apt-get -o Acquire::Retries=0 -o Acquire::http::Timeout=30 update && \
    DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=0 -o Acquire::http::Timeout=30 install -y --no-install-recommends \
      openssh-server openssh-client sshpass samba smbclient apache2 apache2-utils \
      openssl ca-certificates curl procps && \
    rm -rf /var/lib/apt/lists/* /etc/ssh/ssh_host_* && \
    a2enmod ssl dav dav_fs auth_basic authn_file && a2dissite 000-default && \
    dpkg-query -W > /fixture-packages.txt
ARG FIXTURE_UID=1000
ARG FIXTURE_GID=1000
RUN groupadd -g "$FIXTURE_GID" fixture && \
    useradd -u "$FIXTURE_UID" -g fixture -m -s /bin/bash fixture && \
    useradd -g fixture -m -s /bin/bash nopty && \
    mkdir -p /run/sshd /run/apache2 /var/lock/apache2
COPY --from=sftpgo /usr/local/bin/sftpgo /usr/local/bin/sftpgo
COPY --from=rclone /usr/local/bin/rclone /usr/local/bin/rclone
COPY config /opt/fixture/config
COPY scripts /opt/fixture/scripts
ENTRYPOINT ["/bin/bash", "/opt/fixture/scripts/serve.sh"]
