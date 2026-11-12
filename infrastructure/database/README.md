# Database

`init/01-create-databases.sh` runs once on an empty PostgreSQL volume and creates one database and one login role per service (`<svc>_db` owned by `gp_<svc>`). Tables are created by each service's own Flyway migrations, never here. Policy: [04-data-architecture.md](../../docs/architecture/04-data-architecture.md).
