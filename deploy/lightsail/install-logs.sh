#!/usr/bin/env bash
# Run as root on the Ubuntu Lightsail host before creating Caddy or Grafana.
set -euo pipefail
cd -- "$(dirname -- "$0")"
systemctl is-active --quiet cron
install -d -o syslog -g syslog -m 0700 /var/log/clustar
install -m 0755 prune-logs /usr/local/sbin/clustar-prune-logs
cat > /etc/cron.d/clustar-logs <<'CRON'
@reboot syslog /usr/local/sbin/clustar-prune-logs
0 * * * * syslog /usr/local/sbin/clustar-prune-logs
CRON
chmod 0644 /etc/cron.d/clustar-logs
install -d /etc/systemd/system/docker.service.d
printf '[Unit]\nWants=rsyslog.service\nAfter=rsyslog.service\n' > /etc/systemd/system/docker.service.d/clustar-logs.conf
systemctl daemon-reload
target=/etc/rsyslog.d/30-clustar.conf
if ! cmp -s clustar-logs.conf "$target" || [[ ! -S /var/log/clustar/syslog.sock ]]; then
  install -m 0644 clustar-logs.conf "$target"
  rsyslogd -N1
  systemctl restart rsyslog
fi
test -S /var/log/clustar/syslog.sock
runuser -u syslog -- /usr/local/sbin/clustar-prune-logs
