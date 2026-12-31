# Database Setup

ItemLimiter saves player data (like how many items they got) in a database. This data stays between server restarts.

## SQLite (Default)

SQLite works right away with no setup. The database file is at `plugins/ItemLimiter/database.db`.

```yaml
# config.yml
database:
  type: "sqlite"
  sqlite:
    file: "database.db"
```

**Good for:** Single servers, small and medium servers.

## MySQL

For bigger servers or server networks, you can use MySQL:

```yaml
# config.yml
database:
  type: "mysql"
  mysql:
    host: "localhost:3306"
    username: "your_username"
    password: "your_password"
    database: "item_limiter"
```

Note: `host` and `port` go together in one string (e.g., `"localhost:3306"`).

**Good for:** Server networks (BungeeCord, Velocity), big servers with many players.

## What Data is Saved

The `usage_stats` table saves:

| Column | What it stores |
|--------|---------------|
| `uuid` | Player UUID, all zeros for the `global` count |
| `category` | Always `item` |
| `target` | Item name from `items.yml` |
| `action` | Always `sources` |
| `count` | How many times the item was gotten |
| `last_used` | When the count last changed |

This data is used for `limit.sources.per_player` and `limit.sources.global`.

## Good to Know

- The SQLite file is created on first start. A MySQL database has to exist already, the plugin only creates its table
- Servers that share one MySQL database add their counts together. Each server reads the counts when it starts, so a `global` limit is not exact across servers that run at the same time
- If you switch from SQLite to MySQL, your old data is **not** moved
- Database work runs in the background and does not slow down the server
- **Backups:** For SQLite, copy `plugins/ItemLimiter/database.db`. For MySQL, use your MySQL backup tools
