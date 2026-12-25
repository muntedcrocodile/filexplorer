#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
case "${1:-}" in
  ssh|sftp-only)
    password=$(cat /secrets/password)
    printf 'fixture:%s\nnopty:%s\n' "$password" "$password" | chpasswd
    unset password
    # A stable real filesystem mapping: both the shell cwd and SFTP root start /data.
    usermod -d /data fixture
    if [[ $1 == ssh ]]; then conf=sshd; else conf=sftp-only; fi
    /usr/sbin/sshd -t -f "/opt/fixture/config/$conf.conf"
    exec /usr/sbin/sshd -D -e -f "/opt/fixture/config/$conf.conf"
    ;;
  smb)
    { cat /secrets/password; cat /secrets/password; } | smbpasswd -s -a fixture >/dev/null
    testparm -s /opt/fixture/config/smb.conf >/dev/null
    exec /usr/sbin/smbd --foreground --no-process-group --debug-stdout --configfile=/opt/fixture/config/smb.conf
    ;;
  webdav)
    # Debian's envvars load enabled modules; only this site/listener is enabled.
    cp /opt/fixture/config/webdav.conf /etc/apache2/sites-enabled/fixture.conf
    printf 'Listen 443\n' > /etc/apache2/ports.conf
    sed -i '/^Listen 443$/d' /etc/apache2/sites-enabled/fixture.conf
    export APACHE_RUN_USER=fixture APACHE_RUN_GROUP=fixture
    # Debian's supplied envvars intentionally refers to optional unset variables.
    set +u
    source /etc/apache2/envvars
    set -u
    chown fixture:fixture /var/lock/apache2
    /usr/sbin/apache2 -t
    exec /usr/sbin/apache2 -DFOREGROUND
    ;;
  *) echo 'Unknown fixture service' >&2; exit 2 ;;
esac
