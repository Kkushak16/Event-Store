# Put the demo on the internet

You need a Linux server with 4 GB of memory and Docker, and a domain name that points to it. Open ports 80 and 443 only.

```bash
git clone https://github.com/Kkushak16/Event-Store.git && cd Event-Store
cp deploy/.env.example deploy/.env   # then fill it in
docker compose --env-file deploy/.env -f compose.yaml -f deploy/compose.prod.yaml up -d --build
```

Caddy gets the HTTPS certificate and shares the requests between two API servers. The setup refuses to start without your own passwords.

What is different from the local setup:

- Visitors get a customer, a friend, a shop and an auditor, but no operator keys.
- Webhooks go to public HTTPS addresses only.
- The database and the API servers have no public ports.

## Keep the evidence somewhere else

The published seals are in a Docker volume on the same server. Copy them to another machine regularly, because someone who controls this server could change both the ledger and this file:

```bash
docker compose cp api1:/seals/anchors.log ./anchors.log
```

## Clean up

Each visitor adds data that the app is not allowed to delete. To start again with an empty ledger, remove the database and the seals together. **This deletes everything:**

```bash
docker compose --env-file deploy/.env -f compose.yaml -f deploy/compose.prod.yaml down -v
```

Run `up` again afterwards.
