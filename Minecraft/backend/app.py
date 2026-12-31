import hmac
import os
from contextlib import asynccontextmanager
from uuid import UUID

import pymysql
from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException, Query
from pydantic import BaseModel, Field

load_dotenv()

API_KEY = os.environ["API_KEY"]
if len(API_KEY) < 32 or API_KEY.startswith("CHANGE_THIS"):
    raise RuntimeError("API_KEY must be a random value of at least 32 characters")

MAX_MONEY = 10**15
MAX_PRICE = 10**12
MAX_LISTINGS = 45

SCHEMA = (
    """CREATE TABLE IF NOT EXISTS players (
        uuid CHAR(36) PRIMARY KEY,
        name VARCHAR(32) NOT NULL,
        balance BIGINT UNSIGNED NOT NULL DEFAULT 0,
        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
    ) ENGINE=InnoDB""",
    """CREATE TABLE IF NOT EXISTS listings (
        seq BIGINT AUTO_INCREMENT PRIMARY KEY,
        id CHAR(36) NOT NULL UNIQUE,
        seller CHAR(36) NOT NULL,
        item MEDIUMTEXT NOT NULL,
        price BIGINT UNSIGNED NOT NULL,
        status ENUM('active','sold','cancelled') NOT NULL DEFAULT 'active',
        buyer CHAR(36) NULL,
        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
        INDEX (status, seq),
        INDEX (seller, status),
        FOREIGN KEY (seller) REFERENCES players(uuid)
    ) ENGINE=InnoDB""",
    """CREATE TABLE IF NOT EXISTS deliveries (
        id BIGINT AUTO_INCREMENT PRIMARY KEY,
        player CHAR(36) NOT NULL,
        listing CHAR(36) NOT NULL UNIQUE,
        item MEDIUMTEXT NOT NULL,
        token CHAR(36) NULL,
        INDEX (player, token),
        FOREIGN KEY (player) REFERENCES players(uuid)
    ) ENGINE=InnoDB""",
)


def connect():
    return pymysql.connect(
        host=os.getenv("DB_HOST", "127.0.0.1"),
        port=int(os.getenv("DB_PORT", "3306")),
        user=os.environ["DB_USER"],
        password=os.environ["DB_PASSWORD"],
        database=os.environ["DB_NAME"],
        charset="utf8mb4",
        cursorclass=pymysql.cursors.DictCursor,
        autocommit=False,
        connect_timeout=5,
    )


def transaction(work):
    for attempt in range(3):
        connection = connect()
        try:
            with connection.cursor() as cursor:
                cursor.execute("SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED")
                result = work(cursor)
            connection.commit()
            return result
        except (pymysql.err.OperationalError, pymysql.err.IntegrityError) as error:
            connection.rollback()
            if attempt == 2 or error.args[0] not in (1062, 1205, 1213):
                raise
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()


@asynccontextmanager
async def lifespan(_):
    def create(cursor):
        for statement in SCHEMA:
            cursor.execute(statement)

    transaction(create)
    yield


def authorize(x_api_key: str = Header(default="")):
    if not hmac.compare_digest(x_api_key.encode(), API_KEY.encode()):
        raise HTTPException(401, "unauthorized")


app = FastAPI(
    lifespan=lifespan,
    dependencies=[Depends(authorize)],
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)


class Join(BaseModel):
    uuid: UUID
    name: str = Field(min_length=1, max_length=32)


class Add(BaseModel):
    uuid: UUID
    amount: int = Field(ge=1, le=MAX_PRICE)


class Sell(BaseModel):
    id: UUID
    seller: UUID
    item: str = Field(min_length=1, max_length=1_000_000, pattern=r"^[A-Za-z0-9+/=]+$")
    price: int = Field(ge=100, le=MAX_PRICE)


class Buy(BaseModel):
    buyer: UUID


class Cancel(BaseModel):
    seller: UUID


class Claim(BaseModel):
    player: UUID
    token: UUID


def lock_player(cursor, uuid):
    cursor.execute("SELECT balance FROM players WHERE uuid=%s FOR UPDATE", (uuid,))
    row = cursor.fetchone()
    if row is None:
        raise HTTPException(400, "unknown_player")
    return row["balance"]


def lock_listing(cursor, listing_id):
    cursor.execute("SELECT * FROM listings WHERE id=%s FOR UPDATE", (listing_id,))
    row = cursor.fetchone()
    if row is None or row["status"] != "active":
        raise HTTPException(409, "not_available")
    return row


def deliver(cursor, player, listing):
    cursor.execute(
        "INSERT INTO deliveries (player, listing, item) VALUES (%s, %s, %s)",
        (player, listing["id"], listing["item"]),
    )


@app.post("/players/join")
def join(body: Join):
    def work(cursor):
        cursor.execute(
            "INSERT INTO players (uuid, name) VALUES (%s, %s) ON DUPLICATE KEY UPDATE name=%s",
            (str(body.uuid), body.name, body.name),
        )
        return {"balance": lock_player(cursor, str(body.uuid))}

    return transaction(work)


@app.post("/admin/add")
def add(body: Add):
    def work(cursor):
        balance = min(lock_player(cursor, str(body.uuid)) + body.amount, MAX_MONEY)
        cursor.execute("UPDATE players SET balance=%s WHERE uuid=%s", (balance, str(body.uuid)))
        return {"balance": balance}

    return transaction(work)


@app.get("/shop/{uuid}")
def shop(uuid: UUID, page: int = Query(0, ge=0, le=100000)):
    def work(cursor):
        balance = lock_player(cursor, str(uuid))
        cursor.execute("SELECT COUNT(*) AS total FROM listings WHERE status='active'")
        pages = max(1, (cursor.fetchone()["total"] + 44) // 45)
        current = min(page, pages - 1)
        cursor.execute(
            "SELECT l.id, l.seller, p.name AS seller_name, l.item, l.price FROM listings l "
            "JOIN players p ON p.uuid=l.seller WHERE l.status='active' "
            "ORDER BY l.seq DESC LIMIT 45 OFFSET %s",
            (current * 45,),
        )
        return {"balance": balance, "page": current, "pages": pages, "listings": cursor.fetchall()}

    return transaction(work)


@app.post("/listings")
def sell(body: Sell):
    def work(cursor):
        seller = str(body.seller)
        lock_player(cursor, seller)
        cursor.execute("SELECT seller, item, price FROM listings WHERE id=%s", (str(body.id),))
        existing = cursor.fetchone()
        if existing:
            if existing == {"seller": seller, "item": body.item, "price": body.price}:
                return {"ok": True}
            raise HTTPException(409, "id_conflict")
        cursor.execute(
            "SELECT COUNT(*) AS total FROM listings WHERE seller=%s AND status='active'", (seller,)
        )
        if cursor.fetchone()["total"] >= MAX_LISTINGS:
            raise HTTPException(409, "listing_limit")
        cursor.execute(
            "INSERT INTO listings (id, seller, item, price) VALUES (%s, %s, %s, %s)",
            (str(body.id), seller, body.item, body.price),
        )
        return {"ok": True}

    return transaction(work)


@app.post("/listings/{listing_id}/buy")
def buy(listing_id: UUID, body: Buy):
    def work(cursor):
        buyer = str(body.buyer)
        listing = lock_listing(cursor, str(listing_id))
        seller = listing["seller"]
        if seller == buyer:
            raise HTTPException(409, "own_listing")
        balances = {uuid: lock_player(cursor, uuid) for uuid in sorted((buyer, seller))}
        price = listing["price"]
        if balances[buyer] < price:
            raise HTTPException(409, "no_money")
        if balances[seller] + price > MAX_MONEY:
            raise HTTPException(409, "seller_full")
        cursor.execute("UPDATE players SET balance=balance-%s WHERE uuid=%s", (price, buyer))
        cursor.execute("UPDATE players SET balance=balance+%s WHERE uuid=%s", (price, seller))
        cursor.execute(
            "UPDATE listings SET status='sold', buyer=%s WHERE id=%s", (buyer, listing["id"])
        )
        deliver(cursor, buyer, listing)
        return {"seller": seller, "price": price, "balance": balances[buyer] - price}

    return transaction(work)


@app.post("/listings/{listing_id}/cancel")
def cancel(listing_id: UUID, body: Cancel):
    def work(cursor):
        listing = lock_listing(cursor, str(listing_id))
        if listing["seller"] != str(body.seller):
            raise HTTPException(409, "not_owner")
        cursor.execute("UPDATE listings SET status='cancelled' WHERE id=%s", (listing["id"],))
        deliver(cursor, listing["seller"], listing)
        return {"ok": True}

    return transaction(work)


@app.get("/deliveries/{uuid}")
def deliveries(uuid: UUID):
    def work(cursor):
        cursor.execute(
            "SELECT id FROM deliveries WHERE player=%s AND token IS NULL ORDER BY id LIMIT 100",
            (str(uuid),),
        )
        return {"ids": [row["id"] for row in cursor.fetchall()]}

    return transaction(work)


@app.post("/deliveries/{delivery_id}/claim")
def claim(delivery_id: int, body: Claim):
    def work(cursor):
        cursor.execute("SELECT * FROM deliveries WHERE id=%s FOR UPDATE", (delivery_id,))
        row = cursor.fetchone()
        if row is None or row["player"] != str(body.player):
            raise HTTPException(409, "not_found")
        if row["token"] not in (None, str(body.token)):
            raise HTTPException(409, "already_claimed")
        cursor.execute("UPDATE deliveries SET token=%s WHERE id=%s", (str(body.token), delivery_id))
        return {"item": row["item"]}

    return transaction(work)
