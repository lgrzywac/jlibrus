Put your TLS certificate here before starting the `nginx` service:

- `fullchain.pem` - certificate (+ intermediates), PEM format
- `privkey.pem` - private key, PEM format

These are the same file names Let's Encrypt/certbot produces under
`/etc/letsencrypt/live/<domain>/`. Nothing else in this directory is read by nginx.
If you obtain certs on the host via certbot, you can symlink or copy those two files here,
or point the `nginx` service's volume mount in `docker-compose.yml` straight at
`/etc/letsencrypt/live/<domain>` instead.

Edit `server_name` in `nginx/nginx.conf` to your actual domain once you know it.

Never commit real certificate/key files (see `.gitignore`).
