#!/usr/bin/env python3
"""Load and dispatch simulator for Tomato Live (Python stdlib only).

Seeds riders, restaurants, and customers via POST /api/eval/actors, streams
moving rider GPS pings every 5 seconds, drives orders end-to-end through
payment -> READY -> offer accept -> PICKED_UP -> DELIVERED, and reports
double assignments, capacity violations, and assignment latency (p50/p95/max).
"""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
import hashlib
import hmac
import http.client
import json
import math
import os
import random
import ssl
import statistics
import sys
import threading
import time
from typing import Any
from urllib.parse import urlparse
import uuid


@dataclass
class Actor:
    id: str
    token: str


@dataclass
class RiderState:
    id: str
    token: str
    capacity: int
    lat: float
    lng: float
    heading_rad: float
    lock: threading.Lock = field(default_factory=threading.Lock)
    in_flight_orders: set[str] = field(default_factory=set)
    max_concurrent: int = 0


@dataclass
class OrderRecord:
    order_id: str
    customer: Actor
    restaurant: Actor
    total: str
    delivery_lat: float
    delivery_lng: float
    ready_at: float | None = None
    assigned_at: float | None = None
    assigned_rider_id: str | None = None
    delivered: bool = False
    failed_reason: str | None = None


class HttpClientPool:
    """Thread-local HTTP/HTTPS keep-alive client using only stdlib."""

    def __init__(self, base_url: str, timeout: float = 20.0) -> None:
        parsed = urlparse(base_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"Invalid --base-url: {base_url}")
        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.timeout = timeout
        self._local = threading.local()

    def _get_conn(self) -> http.client.HTTPConnection:
        conn = getattr(self._local, "conn", None)
        if conn is None:
            if self.scheme == "https":
                conn = http.client.HTTPSConnection(
                    self.host,
                    self.port,
                    timeout=self.timeout,
                    context=ssl.create_default_context(),
                )
            else:
                conn = http.client.HTTPConnection(self.host, self.port, timeout=self.timeout)
            self._local.conn = conn
        return conn

    def _reset_conn(self) -> None:
        conn = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except OSError:
                pass
            self._local.conn = None

    def request(
        self,
        method: str,
        path: str,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
    ) -> tuple[int, str]:
        full_path = f"{self.base_path}{path}"
        req_headers = {"Connection": "keep-alive", "Accept": "application/json"}
        if body is not None:
            req_headers["Content-Type"] = "application/json"
            req_headers["Content-Length"] = str(len(body))
        if headers:
            req_headers.update(headers)

        for attempt in range(2):
            conn = self._get_conn()
            try:
                conn.request(method, full_path, body=body, headers=req_headers)
                resp = conn.getresponse()
                data = resp.read().decode("utf-8", errors="replace")
                if resp.status == 0:
                    raise http.client.HTTPException("Empty status")
                return resp.status, data
            except (http.client.HTTPException, OSError):
                self._reset_conn()
                if attempt == 1:
                    raise
        raise RuntimeError("Unreachable")

    def json_request(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
        token: str | None = None,
        extra_headers: dict[str, str] | None = None,
    ) -> tuple[int, Any, str]:
        headers: dict[str, str] = {}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if extra_headers:
            headers.update(extra_headers)
        body = json.dumps(payload).encode("utf-8") if payload is not None else None
        status, raw = self.request(method, path, body=body, headers=headers)
        parsed: Any = None
        if raw:
            try:
                parsed = json.loads(raw)
            except json.JSONDecodeError:
                parsed = None
        return status, parsed, raw


def sign_webhook(secret: str, raw_body: bytes, timestamp: int | None = None) -> str:
    ts = timestamp if timestamp is not None else int(time.time())
    signed = f"{ts}.".encode("utf-8") + raw_body
    digest = hmac.new(secret.encode("utf-8"), signed, hashlib.sha256).hexdigest()
    return f"t={ts},v1={digest}"


def offset_lat_lng(base_lat: float, base_lng: float, dx_km: float, dy_km: float) -> tuple[float, float]:
    lat = base_lat + (dy_km / 111.0)
    cos_lat = max(0.1, math.cos(math.radians(base_lat)))
    lng = base_lng + (dx_km / (111.0 * cos_lat))
    return lat, lng


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = (len(ordered) - 1) * (p / 100.0)
    low = math.floor(index)
    high = math.ceil(index)
    if low == high:
        return ordered[low]
    weight = index - low
    return ordered[low] * (1.0 - weight) + ordered[high] * weight


class Simulator:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.rng = random.Random(args.seed)
        self.client = HttpClientPool(args.base_url, timeout=args.http_timeout)

        self.riders: list[RiderState] = []
        self.restaurants: list[Actor] = []
        self.customers: list[Actor] = []

        self.state_lock = threading.Lock()
        self.orders: dict[str, OrderRecord] = {}
        self.accepted_counts: dict[str, int] = {}
        self.accepted_riders: dict[str, list[str]] = {}
        self.assignment_latencies_ms: list[float] = []
        self.double_assignments = 0
        self.capacity_violations = 0
        self.order_errors: list[str] = []
        self.ping_count = 0
        self.ping_errors = 0
        self.offer_poll_errors = 0
        self.accept_conflicts = 0
        self.delivered_count = 0
        self.external_delivered_count = 0

        self.stop_event = threading.Event()
        self.delivery_executor = ThreadPoolExecutor(max_workers=max(16, args.concurrency))

    def log_verbose(self, message: str) -> None:
        if self.args.verbose:
            print(f"[sim] {message}", flush=True)

    def seed_actors(self) -> None:
        payload = {
            "riders": self.args.riders,
            "restaurants": self.args.restaurants,
            "customers": self.args.customers,
            "near": {"lat": self.args.lat, "lng": self.args.lng},
            "rider_capacity": self.args.rider_capacity,
        }
        status, data, raw = self.client.json_request("POST", "/api/eval/actors", payload=payload)
        if status not in (200, 201) or not isinstance(data, dict):
            raise RuntimeError(
                f"Failed to seed actors (status={status}): {raw}. "
                "Is EVAL_ACTORS_ENABLED=true on the server?"
            )

        for item in data["riders"]:
            angle = self.rng.uniform(0.0, 2.0 * math.pi)
            radius_km = self.rng.uniform(0.1, 1.8)
            lat, lng = offset_lat_lng(
                self.args.lat,
                self.args.lng,
                radius_km * math.cos(angle),
                radius_km * math.sin(angle),
            )
            self.riders.append(
                RiderState(
                    id=item["id"],
                    token=item["token"],
                    capacity=int(item["capacity"]),
                    lat=lat,
                    lng=lng,
                    heading_rad=self.rng.uniform(0.0, 2.0 * math.pi),
                )
            )
        self.restaurants = [Actor(id=r["id"], token=r["token"]) for r in data["restaurants"]]
        self.customers = [Actor(id=c["id"], token=c["token"]) for c in data["customers"]]
        print(
            f"Seeded {len(self.riders)} riders (capacity={self.args.rider_capacity}), "
            f"{len(self.restaurants)} restaurants, {len(self.customers)} customers.",
            flush=True,
        )

    def move_and_ping_rider(self, rider: RiderState) -> None:
        # Move roughly 30-45 meters per 5s ping (~22-32 km/h) while staying near city center.
        step_km = 0.035 * (self.args.ping_interval / 5.0)
        rider.heading_rad += self.rng.uniform(-0.35, 0.35)
        new_lat, new_lng = offset_lat_lng(
            rider.lat,
            rider.lng,
            step_km * math.cos(rider.heading_rad),
            step_km * math.sin(rider.heading_rad),
        )
        # Gently pull back if drifting beyond ~2.5 km from center so riders stay within dispatch radius.
        dy_km = (new_lat - self.args.lat) * 111.0
        dx_km = (new_lng - self.args.lng) * 111.0 * max(0.1, math.cos(math.radians(self.args.lat)))
        if math.hypot(dx_km, dy_km) > 2.5:
            rider.heading_rad = math.atan2(-dy_km, -dx_km)

        rider.lat = new_lat
        rider.lng = new_lng
        status, _, _ = self.client.json_request(
            "POST",
            f"/api/riders/{rider.id}/location",
            payload={"lat": round(rider.lat, 6), "lng": round(rider.lng, 6)},
            token=rider.token,
        )
        with self.state_lock:
            self.ping_count += 1
            if status != 200:
                self.ping_errors += 1

    def send_all_pings(self, pool: ThreadPoolExecutor) -> None:
        futures = [pool.submit(self.move_and_ping_rider, rider) for rider in self.riders]
        for fut in futures:
            try:
                fut.result()
            except Exception:
                with self.state_lock:
                    self.ping_errors += 1

    def ping_loop(self, pool: ThreadPoolExecutor) -> None:
        while not self.stop_event.wait(self.args.ping_interval):
            self.send_all_pings(pool)

    def create_pay_and_ready_order(self, index: int) -> None:
        customer = self.customers[index % len(self.customers)]
        restaurant = self.restaurants[index % len(self.restaurants)]
        angle = self.rng.uniform(0.0, 2.0 * math.pi)
        dist_km = self.rng.uniform(0.3, 2.2)
        del_lat, del_lng = offset_lat_lng(
            self.args.lat,
            self.args.lng,
            dist_km * math.cos(angle),
            dist_km * math.sin(angle),
        )
        qty = self.rng.randint(1, 3)
        unit_price = self.rng.choice([120, 150, 180, 220, 250])
        payload = {
            "restaurantId": restaurant.id,
            "items": [{"name": f"Sim Dish {index % 12}", "quantity": qty, "unitPrice": unit_price}],
            "deliveryLocation": {"lat": round(del_lat, 6), "lng": round(del_lng, 6)},
        }
        idem_key = f"sim-{uuid.uuid4()}"

        try:
            status, order_data, raw = self.client.json_request(
                "POST",
                "/api/orders",
                payload=payload,
                token=customer.token,
                extra_headers={"Idempotency-Key": idem_key},
            )
            if status not in (200, 201) or not isinstance(order_data, dict):
                self._record_order_error(f"order #{index} create failed ({status}): {raw}")
                return

            order_id = order_data["id"]
            total = order_data["total"]
            record = OrderRecord(
                order_id=order_id,
                customer=customer,
                restaurant=restaurant,
                total=str(total),
                delivery_lat=del_lat,
                delivery_lng=del_lng,
            )
            with self.state_lock:
                self.orders[order_id] = record

            webhook_payload = {
                "id": f"evt_sim_{uuid.uuid4().hex}",
                "type": "payment.succeeded",
                "data": {"order_id": order_id, "amount": total},
            }
            raw_webhook = json.dumps(webhook_payload, separators=(",", ":")).encode("utf-8")
            sig = sign_webhook(self.args.webhook_secret, raw_webhook)
            w_status, w_raw = self.client.request(
                "POST",
                "/api/payments/webhook",
                body=raw_webhook,
                headers={"X-Signature": sig},
            )
            if w_status != 200:
                self._record_order_error(f"order {order_id} webhook failed ({w_status}): {w_raw}")
                return

            ready_status, _, r_raw = self.client.json_request(
                "POST",
                f"/api/orders/{order_id}/status",
                payload={"status": "READY"},
                token=restaurant.token,
            )
            if ready_status != 200:
                self._record_order_error(f"order {order_id} READY failed ({ready_status}): {r_raw}")
                return

            ready_ts = time.monotonic()
            with self.state_lock:
                record.ready_at = ready_ts
            self.log_verbose(f"order #{index} ({order_id}) READY")
        except Exception as exc:
            self._record_order_error(f"order #{index} exception: {exc}")

    def _record_order_error(self, message: str) -> None:
        with self.state_lock:
            self.order_errors.append(message)
        self.log_verbose(f"ERROR: {message}")

    def poll_rider_once(self, rider: RiderState) -> None:
        try:
            status, data, _ = self.client.json_request(
                "GET",
                f"/api/riders/{rider.id}/offers",
                token=rider.token,
            )
            if status != 200 or not isinstance(data, dict):
                with self.state_lock:
                    self.offer_poll_errors += 1
                return
            offers = data.get("offers", [])
            for offer in offers:
                offer_id = offer["offer_id"]
                order_id = offer["order_id"]
                self.try_accept_offer(rider, offer_id, order_id)
        except Exception:
            with self.state_lock:
                self.offer_poll_errors += 1

    def try_accept_offer(self, rider: RiderState, offer_id: str, order_id: str) -> None:
        with rider.lock:
            status, _, _ = self.client.json_request(
                "POST",
                f"/api/riders/{rider.id}/offers/{offer_id}/accept",
                token=rider.token,
            )
            if status == 409:
                with self.state_lock:
                    self.accept_conflicts += 1
                return
            if status != 200:
                self._record_order_error(
                    f"rider {rider.id} accept offer {offer_id} failed ({status})"
                )
                return

            accepted_ts = time.monotonic()
            rider.in_flight_orders.add(order_id)
            active_now = len(rider.in_flight_orders)
            if active_now > rider.max_concurrent:
                rider.max_concurrent = active_now
            violated = active_now > rider.capacity

        with self.state_lock:
            prev_count = self.accepted_counts.get(order_id, 0)
            self.accepted_counts[order_id] = prev_count + 1
            self.accepted_riders.setdefault(order_id, []).append(rider.id)
            if prev_count >= 1:
                self.double_assignments += 1
            if violated:
                self.capacity_violations += 1
            record = self.orders.get(order_id)
            if record is not None:
                record.assigned_at = accepted_ts
                record.assigned_rider_id = rider.id
                if record.ready_at is not None:
                    self.assignment_latencies_ms.append((accepted_ts - record.ready_at) * 1000.0)

        self.delivery_executor.submit(self.complete_delivery, rider, order_id)

    def complete_delivery(self, rider: RiderState, order_id: str) -> None:
        try:
            if self.args.pickup_seconds > 0:
                time.sleep(self.args.pickup_seconds)
            p_status, _, p_raw = self.client.json_request(
                "POST",
                f"/api/orders/{order_id}/status",
                payload={"status": "PICKED_UP"},
                token=rider.token,
            )
            if p_status != 200:
                self._record_order_error(f"order {order_id} PICKED_UP failed ({p_status}): {p_raw}")
                return

            if self.args.delivery_seconds > 0:
                time.sleep(self.args.delivery_seconds)

            with rider.lock:
                d_status, _, d_raw = self.client.json_request(
                    "POST",
                    f"/api/orders/{order_id}/status",
                    payload={"status": "DELIVERED"},
                    token=rider.token,
                )
                if d_status != 200:
                    self._record_order_error(
                        f"order {order_id} DELIVERED failed ({d_status}): {d_raw}"
                    )
                    return
                rider.in_flight_orders.discard(order_id)

            with self.state_lock:
                record = self.orders.get(order_id)
                if record is not None:
                    record.delivered = True
                    self.delivered_count += 1
                else:
                    self.external_delivered_count += 1
        except Exception as exc:
            self._record_order_error(f"order {order_id} delivery exception: {exc}")

    def offer_poll_loop(self, pool: ThreadPoolExecutor) -> None:
        while not self.stop_event.is_set():
            start = time.monotonic()
            futures = [pool.submit(self.poll_rider_once, rider) for rider in self.riders]
            for fut in futures:
                fut.result()
            elapsed = time.monotonic() - start
            remaining = max(0.0, self.args.poll_interval - elapsed)
            if remaining > 0:
                self.stop_event.wait(remaining)

    def run_orders(self) -> None:
        start = time.monotonic()
        with ThreadPoolExecutor(max_workers=self.args.concurrency) as order_pool:
            futures = []
            for i in range(self.args.orders):
                if self.args.duration_seconds > 0:
                    target_time = start + (i * self.args.duration_seconds / self.args.orders)
                    sleep_for = target_time - time.monotonic()
                    if sleep_for > 0:
                        time.sleep(sleep_for)
                futures.append(order_pool.submit(self.create_pay_and_ready_order, i))
            for fut in as_completed(futures):
                fut.result()

    def wait_for_deliveries(self) -> None:
        deadline = time.monotonic() + self.args.max_wait_seconds
        last_print = 0.0
        while time.monotonic() < deadline:
            with self.state_lock:
                delivered = self.delivered_count
                failed = len(self.order_errors)
                assigned = sum(1 for rec in self.orders.values() if rec.assigned_rider_id is not None)
            if delivered + failed >= self.args.orders:
                return
            now = time.monotonic()
            if now - last_print >= 5.0:
                print(
                    f"Progress: assigned={assigned}/{self.args.orders}, "
                    f"delivered={delivered}/{self.args.orders}, errors={failed}",
                    flush=True,
                )
                last_print = now
            time.sleep(0.5)

    def verify_final_orders(self) -> tuple[int, int]:
        """Cross-check final server state for every created order."""
        not_delivered = 0
        rider_mismatch = 0
        with self.state_lock:
            snapshot = list(self.orders.values())

        def check_one(rec: OrderRecord) -> tuple[bool, bool]:
            status, data, _ = self.client.json_request(
                "GET", f"/api/orders/{rec.order_id}", token=rec.customer.token
            )
            if status != 200 or not isinstance(data, dict):
                return True, False
            bad_status = data.get("status") != "DELIVERED"
            bad_rider = rec.assigned_rider_id is not None and data.get("riderId") != rec.assigned_rider_id
            return bad_status, bad_rider

        with ThreadPoolExecutor(max_workers=self.args.concurrency) as pool:
            for bad_status, bad_rider in pool.map(check_one, snapshot):
                if bad_status:
                    not_delivered += 1
                if bad_rider:
                    rider_mismatch += 1
        return not_delivered, rider_mismatch

    def run(self) -> int:
        overall_start = time.monotonic()
        self.seed_actors()

        ping_pool = ThreadPoolExecutor(max_workers=min(32, max(4, len(self.riders))))
        poll_pool = ThreadPoolExecutor(max_workers=min(32, max(4, len(self.riders))))
        try:
            # Prime Redis GEO before dispatching orders.
            self.send_all_pings(ping_pool)
            print(f"Initial GPS pings sent for {len(self.riders)} riders.", flush=True)

            ping_thread = threading.Thread(target=self.ping_loop, args=(ping_pool,), daemon=True)
            poll_thread = threading.Thread(target=self.offer_poll_loop, args=(poll_pool,), daemon=True)
            ping_thread.start()
            poll_thread.start()

            mode = (
                f"paced over {self.args.duration_seconds}s"
                if self.args.duration_seconds > 0
                else "burst"
            )
            print(
                f"Submitting {self.args.orders} orders ({mode}) across {len(self.riders)} riders...",
                flush=True,
            )
            self.run_orders()
            self.wait_for_deliveries()
        finally:
            self.stop_event.set()
            ping_pool.shutdown(wait=True)
            poll_pool.shutdown(wait=True)
            self.delivery_executor.shutdown(wait=True)

        not_delivered, rider_mismatch = self.verify_final_orders()
        elapsed = time.monotonic() - overall_start

        max_seen_concurrent = max((r.max_concurrent for r in self.riders), default=0)
        latencies = self.assignment_latencies_ms
        p50 = percentile(latencies, 50)
        p95 = percentile(latencies, 95)
        avg = statistics.fmean(latencies) if latencies else 0.0
        mx = max(latencies) if latencies else 0.0
        mn = min(latencies) if latencies else 0.0

        print("\n=== Simulation Summary ===")
        print(f"Elapsed:                  {elapsed:.2f} s")
        print(f"Orders target/created:    {self.args.orders} / {len(self.orders)}")
        print(f"Orders delivered:         {self.delivered_count}")
        if self.external_delivered_count > 0:
            print(f"Pre-existing delivered:   {self.external_delivered_count}")
        print(f"Orders not delivered:     {not_delivered}")
        print(f"Order errors:             {len(self.order_errors)}")
        print(f"Double assignments:       {self.double_assignments}")
        print(f"Server rider mismatches:  {rider_mismatch}")
        print(f"Capacity violations:      {self.capacity_violations}")
        print(f"Max concurrent/rider:     {max_seen_concurrent} (limit={self.args.rider_capacity})")
        print(f"Accept 409 conflicts:     {self.accept_conflicts}")
        print(f"GPS pings sent/errors:    {self.ping_count} / {self.ping_errors}")
        print(f"Offer poll errors:        {self.offer_poll_errors}")
        print(
            f"Assign latency (ms):      min={mn:.0f}, p50={p50:.0f}, "
            f"avg={avg:.0f}, p95={p95:.0f}, max={mx:.0f}"
        )

        if self.order_errors:
            print("\nSample errors (up to 10):")
            for err in self.order_errors[:10]:
                print(f"  - {err}")

        ok = (
            self.delivered_count == self.args.orders
            and not_delivered == 0
            and len(self.order_errors) == 0
            and self.double_assignments == 0
            and rider_mismatch == 0
            and self.capacity_violations == 0
        )
        print(f"\nResult: {'PASS' if ok else 'FAIL'}")
        return 0 if ok else 1


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Tomato Live order dispatch simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=50)
    parser.add_argument("--rider-capacity", type=int, default=2)
    parser.add_argument(
        "--duration-seconds",
        type=float,
        default=0.0,
        help="Spread order submissions evenly over this many seconds (0 = burst).",
    )
    parser.add_argument(
        "--webhook-secret",
        default=os.environ.get("PAYMENT_WEBHOOK_SECRET", ""),
        help="HMAC secret (defaults to PAYMENT_WEBHOOK_SECRET env var).",
    )
    parser.add_argument("--ping-interval", type=float, default=5.0)
    parser.add_argument("--poll-interval", type=float, default=0.5)
    parser.add_argument("--pickup-seconds", type=float, default=0.2)
    parser.add_argument("--delivery-seconds", type=float, default=1.5)
    parser.add_argument("--max-wait-seconds", type=float, default=180.0)
    parser.add_argument("--http-timeout", type=float, default=20.0)
    parser.add_argument("--concurrency", type=int, default=32)
    parser.add_argument("--lat", type=float, default=12.9716)
    parser.add_argument("--lng", type=float, default=77.5946)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    if not args.webhook_secret:
        parser.error("--webhook-secret or PAYMENT_WEBHOOK_SECRET env var is required")
    if args.orders < 1 or args.riders < 1 or args.restaurants < 1 or args.customers < 1:
        parser.error("orders, riders, restaurants, and customers must be >= 1")
    return args


def main() -> int:
    return Simulator(parse_args()).run()


if __name__ == "__main__":
    sys.exit(main())
