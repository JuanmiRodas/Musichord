#!/usr/bin/env bash
# BitChord Audio: puesta en marcha del servidor en una máquina Ubuntu 24.04 (Oracle Cloud).
# Uso, en la máquina:  sudo bash install.sh <IP pública>
# Se puede repetir sin miedo: no cambia ni la clave de acceso ni el certificado si ya existen.
set -euo pipefail
IP="${1:?falta la IP pública}"
PORT=8443
REPO=https://github.com/JuanmiRodas/Musichord.git
DIR=/opt/bitchord/Musichord

apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq git python3 openssl iptables-persistent > /dev/null

id bitchord > /dev/null 2>&1 || useradd --system --home /var/lib/bitchord --shell /usr/sbin/nologin bitchord
install -d -o bitchord -g bitchord -m 0750 /var/lib/bitchord
install -d -o root -g bitchord -m 0750 /etc/bitchord

# Solo la carpeta server/ del repositorio.
if [ ! -d "$DIR/.git" ]; then
  install -d /opt/bitchord
  git clone -q --depth 1 --filter=blob:none --sparse "$REPO" "$DIR"
  git -C "$DIR" sparse-checkout set server
fi

# Clave de acceso (la escribe Juanmi en la app) y certificado propio (la app lo fija por su huella).
if [ ! -s /etc/bitchord/token ]; then
  openssl rand -hex 32 > /etc/bitchord/token
fi
if [ ! -s /etc/bitchord/cert.pem ]; then
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 \
    -subj "/CN=bitchord-server" -addext "subjectAltName=IP:$IP" \
    -keyout /etc/bitchord/key.pem -out /etc/bitchord/cert.pem 2> /dev/null
fi
chown root:bitchord /etc/bitchord/token /etc/bitchord/cert.pem /etc/bitchord/key.pem
chmod 0640 /etc/bitchord/token /etc/bitchord/key.pem
chmod 0644 /etc/bitchord/cert.pem

cat > /etc/systemd/system/bitchord.service <<EOF
[Unit]
Description=BitChord sync server
After=network-online.target
Wants=network-online.target

[Service]
User=bitchord
Group=bitchord
Environment=BITCHORD_PORT=$PORT
ExecStart=/usr/bin/python3 $DIR/server/bitchord_server.py
Restart=always
RestartSec=5
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/var/lib/bitchord
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF

# Cada 5 minutos: si GitHub tiene una versión nueva de server/, se descarga y se reinicia.
cat > /usr/local/bin/bitchord-update <<EOF
#!/usr/bin/env bash
set -e
cd $DIR
before=\$(git rev-parse HEAD:server 2> /dev/null || echo none)
git fetch -q --depth 1 origin main
git reset -q --hard origin/main
after=\$(git rev-parse HEAD:server)
if [ "\$before" != "\$after" ]; then
  echo "server/ changed (\$before -> \$after): restarting"
  systemctl restart bitchord
fi
EOF
chmod 0755 /usr/local/bin/bitchord-update

cat > /etc/systemd/system/bitchord-update.service <<EOF
[Unit]
Description=BitChord server update from GitHub
[Service]
Type=oneshot
ExecStart=/usr/local/bin/bitchord-update
EOF
cat > /etc/systemd/system/bitchord-update.timer <<EOF
[Unit]
Description=BitChord server update every 5 minutes
[Timer]
OnBootSec=2min
OnUnitActiveSec=5min
[Install]
WantedBy=timers.target
EOF

# El cortafuegos de la imagen de Oracle rechaza todo salvo SSH: se abre el puerto del servidor.
if ! iptables -C INPUT -p tcp --dport $PORT -j ACCEPT 2> /dev/null; then
  iptables -I INPUT 5 -p tcp -m state --state NEW --dport $PORT -j ACCEPT
  netfilter-persistent save > /dev/null
fi

systemctl daemon-reload
systemctl enable --now bitchord.service bitchord-update.timer > /dev/null
systemctl restart bitchord.service
sleep 2
systemctl is-active bitchord.service
curl -sk "https://127.0.0.1:$PORT/health"; echo
PIN=$(openssl x509 -in /etc/bitchord/cert.pem -pubkey -noout | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64)
echo "ADDRESS https://$IP:$PORT"
echo "PIN sha256/$PIN"
echo "TOKEN: sudo cat /etc/bitchord/token  (Juanmi la escribe en la app)"
