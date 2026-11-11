# SPDX-License-Identifier: Apache-2.0
FROM fxh1 AS builder
USER root
COPY inputs/h1_audit.py /inputs/h1_audit.py
RUN rm -f /etc/apt/apt.conf.d/docker-clean && \
    printf '%s\n' \
      'deb [check-valid-until=no] http://snapshot.debian.org/archive/debian/20250224T000000Z bookworm main' \
      'deb [check-valid-until=no] http://snapshot.debian.org/archive/debian-security/20250224T000000Z bookworm-security main' \
      'deb-src [check-valid-until=no] http://snapshot.debian.org/archive/debian/20250224T000000Z bookworm main' \
      'deb-src [check-valid-until=no] http://snapshot.debian.org/archive/debian-security/20250224T000000Z bookworm-security main' \
      > /etc/apt/sources.list && \
    apt-get -o Acquire::Retries=0 -o Acquire::http::Timeout=30 update && \
    apt-get -o Acquire::Retries=0 -o Acquire::http::Timeout=30 -y --no-install-recommends install \
      gcc-12=12.2.0-14 libc6-dev=2.36-9+deb12u9 make=4.3-4.1 patch=2.7.6-7 && \
    python3 /inputs/h1_audit.py --audit
COPY inputs /inputs
RUN python3 /inputs/build_fixture.py --compile
FROM fxh1
COPY --from=builder /runtime /opt/filexplorer-h2
# No compiler, registry fallback, shell/native7 mutation, or automatic installation.
