#!/bin/bash
set -eu
proxy_pid=
app_pid=
finish() {
  trap - TERM INT EXIT
  if [[ -n "$proxy_pid" ]]; then kill -QUIT "$proxy_pid" 2>/dev/null || true; fi
  if [[ -n "$app_pid" ]]; then kill -TERM "$app_pid" 2>/dev/null || true; fi
  wait || true
}
trap finish EXIT
trap 'exit 0' TERM INT
env -i PATH=/usr/bin:/bin QUANT_INGRESS_SHA256="${QUANT_INGRESS_SHA256:?missing local ingress pin}" \
  /opt/akshare/bin/python -B /app/miren_gateway.py
env -i PATH=/usr/sbin:/usr/bin:/bin nginx -t -c /tmp/quant-gateway/paired.conf
SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18081 /app/start-miren.sh &
app_pid=$!
env -i PATH=/usr/bin:/bin /opt/akshare/bin/python - <<'PY'
import http.client,time
for _ in range(150):
    c=http.client.HTTPConnection("127.0.0.1",18081,timeout=2)
    try:
        c.request("GET","/api/quant/auth/registration-config")
        r=c.getresponse()
        if r.status==200 and r.getheader("X-Quant-Environment")=="DEMO":
            break
    except OSError: pass
    finally: c.close()
    time.sleep(1)
else: raise SystemExit("DEMO readiness timeout")
PY
env -i PATH=/usr/sbin:/usr/bin:/bin nginx -c /tmp/quant-gateway/paired.conf -g 'daemon off;' &
proxy_pid=$!
wait -n "$app_pid" "$proxy_pid"
exit 1
