#!/usr/bin/env python3
"""
Generates samples/scenarios/sales-5-items-tradein.json: one sales upgrade order with 5 handsets, each with a
60-day trade-in, as the real source systems send it (OMS, Flowable, fulfilment, provisioning, billing).

Times are offsets in seconds (`t`); the replayer (and the engine-app test) sets eventTime = base + t, so the
scenario can be replayed at any date. Run: python3 tools/scenarios/sales_5_items_tradein.py
"""
import json
from pathlib import Path

ORDER = "ORD-E2E-5001"
ACCOUNT = "ACC-E2E-1"
H, D, M = 3600, 86400, 60
ITEMS = [f"L{i}" for i in range(1, 6)]
MODELS = ["iPhone 16 Pro", "iPhone 16", "iPhone 16 Plus", "iPhone 16e", "iPhone 16 Pro Max"]
OLD = ["iPhone 12", "iPhone 13", "iPhone 11", "iPhone 12 mini", "iPhone 14"]

events = []
seq = 0


def add(t, topic, payload):
    global seq
    seq += 1
    payload = {"eventId": f"e2e-{seq:04d}", **payload}
    events.append({"t": t, "topic": topic, "payload": payload})


def ti(i):
    return f"TI-E2E-5001-{i}"


def order_payload(event_type, status, ti_status):
    return {
        "eventType": event_type, "sourceSystem": "OMS",
        "order": {
            "orderId": ORDER, "orderType": "SALES_UPGRADE", "status": status, "channel": "RETAIL", "region": "EAST",
            "storeId": "STORE-NYC-5", "lineItemCount": 5,
            "customer": {"accountId": ACCOUNT, "accountType": "CONSUMER", "priorityTier": "PLATINUM",
                         "ssn": "000-00-0000", "email": "e2e@example.com", "phoneNumber": "+1-555-0199"},
            "payment": {"cardNumber": "4000000000000002", "cvv": "999", "billingZip": "10001"},
            "lineItems": [
                {"lineItemId": li, "itemType": "HANDSET_SHIP_TO_HOME", "sku": f"IPH-16-{n}", "deviceModel": MODELS[n],
                 "status": status, "fulfillmentMethod": "SHIP_TO_HOME",
                 "tradeIn": {"tradeInOrderId": ti(n + 1), "parentLineItemId": li, "deviceModel": OLD[n],
                             "quotedCreditUsd": 650 - 50 * n, "returnWindowDays": 60, "returnKitCarrier": "UPS",
                             "status": ti_status}}
                for n, li in enumerate(ITEMS)],
        },
    }


def flowable(t, event_type, process, pi, activity=None, parent=None, **variables):
    p = {"eventType": event_type, "processDefinitionKey": process, "processInstanceId": pi,
         "metadata": {"engineHost": "flowable-2", "flowableVersion": "7.0.1"},
         "variables": {"accountId": ACCOUNT, "accountType": "CONSUMER", "customerEmail": "e2e@example.com", **variables}}
    if parent:
        p["parentProcessInstanceId"] = parent
    if activity:
        p.update({"activityId": activity, "activityName": activity.replace("task_", "").replace("_", " "),
                  "activityType": "serviceTask"})
    add(t, "flowable.activity.events", p)


def domain(t, topic, key, event_type, body):
    add(t, topic, {"eventType": event_type, key: {"accountId": ACCOUNT, "accountType": "CONSUMER", **body}})


# --- the order arrives: order, 5 items, 5 trade-ins are created from this one event
add(0, "domain.order.events", order_payload("ORDER_SUBMITTED", "SUBMITTED", "PENDING"))

# --- sales order: Flowable salesOrderBpmn
SALES = "pi-sales-e2e-5001"
ov = {"orderId": ORDER, "orderType": "SALES_UPGRADE"}
flowable(5, "PROCESS_STARTED", "salesOrderBpmn", SALES, **ov)
flowable(6, "VARIABLE_UPDATED", "salesOrderBpmn", SALES, **ov)                       # noise: filtered
flowable(7, "ACTIVITY_STARTED", "salesOrderBpmn", SALES, "gw_route", **ov)           # gateway noise: filtered
flowable(10, "ACTIVITY_STARTED", "salesOrderBpmn", SALES, "task_fraud_check", **ov)
flowable(40, "ACTIVITY_COMPLETED", "salesOrderBpmn", SALES, "task_fraud_check", **ov)
flowable(50, "ACTIVITY_STARTED", "salesOrderBpmn", SALES, "task_payment_auth", **ov)
flowable(70, "ACTIVITY_COMPLETED", "salesOrderBpmn", SALES, "task_payment_auth", **ov)

# --- each item: Flowable itemShipSubBpmn (child of the sales process), then fulfilment, provisioning, billing
for n, li in enumerate(ITEMS):
    pi = f"pi-ship-e2e-5001-{li}"
    iv = {"orderId": ORDER, "orderItemId": li, "orderType": "SALES_UPGRADE", "itemType": "HANDSET_SHIP_TO_HOME",
          "warehouseId": "WH-NJ-1"}
    s = n * 3
    flowable(60 + s, "PROCESS_STARTED", "itemShipSubBpmn", pi, parent=SALES, **iv)
    flowable(80 + s, "ACTIVITY_STARTED", "itemShipSubBpmn", pi, "task_fraud_check", parent=SALES, **iv)
    flowable(100 + s, "ACTIVITY_COMPLETED", "itemShipSubBpmn", pi, "task_fraud_check", parent=SALES, **iv)
    flowable(110 + s, "ACTIVITY_STARTED", "itemShipSubBpmn", pi, "task_payment_auth", parent=SALES, **iv)
    flowable(130 + s, "ACTIVITY_COMPLETED", "itemShipSubBpmn", pi, "task_payment_auth", parent=SALES, **iv)
    ful = {"orderId": ORDER, "lineItemId": li, "orderType": "SALES_UPGRADE", "carrier": "UPS", "warehouseId": "WH-NJ-1",
           "recipientPhone": "+1-555-0199", "deliveryAddress": {"streetLine1": "5 Broadway", "city": "New York"}}
    domain(1 * H + s, "domain.fulfillment.events", "fulfillment", "WAREHOUSE_PICK_STARTED", ful)
    domain(30 * H + s, "domain.fulfillment.events", "fulfillment", "SHIPMENT_DELIVERED", ful)
    prov = {"orderId": ORDER, "lineItemId": li, "orderType": "SALES_UPGRADE", "subscriberMdn": f"555010{n}",
            "imsi": f"31026000000000{n}", "esim": {"smDpVendor": "IDEMIA"}}
    domain(30 * H + 5 * M + s, "domain.provisioning.events", "provisioning", "ESIM_DOWNLOAD_STARTED", prov)
    domain(30 * H + 7 * M + s, "domain.provisioning.events", "provisioning", "ESIM_ACTIVATED", prov)
    bill = {"orderId": ORDER, "lineItemId": li, "orderType": "SALES_UPGRADE", "system": "ENSEMBLE", "cycleCode": "C14"}
    domain(30 * H + 10 * M + s, "domain.billing.events", "billing", "BILLING_SYNC_STARTED", bill)
    domain(30 * H + 12 * M + s, "domain.billing.events", "billing", "BILLING_SYNC_COMPLETED", bill)
    flowable(30 * H + 15 * M + s, "PROCESS_COMPLETED", "itemShipSubBpmn", pi, parent=SALES, **iv)

# --- sales order billing and close
flowable(30 * H + 20 * M, "ACTIVITY_STARTED", "salesOrderBpmn", SALES, "task_billing_sync", **ov)
flowable(30 * H + 25 * M, "ACTIVITY_COMPLETED", "salesOrderBpmn", SALES, "task_billing_sync", **ov)
flowable(30 * H + 30 * M, "PROCESS_COMPLETED", "salesOrderBpmn", SALES, **ov)
# OMS reports the order complete with the whole order body, trade-ins still open: they must NOT close on this
add(30 * H + 31 * M, "domain.order.events", order_payload("ORDER_COMPLETED", "COMPLETED", "AWAITING_RETURN"))

# --- each trade-in: Flowable tradeInMainBpmn, return kit, device back, inspection, credit
for n in range(5):
    t_id, pi = ti(n + 1), f"pi-ti-e2e-5001-{n + 1}"
    tv = {"tradeInOrderId": t_id, "orderId": ORDER, "tradeInDeviceModel": OLD[n]}
    s = n * 7
    flowable(120 + s, "PROCESS_STARTED", "tradeInMainBpmn", pi, **tv)
    ful = {"tradeInOrderId": t_id, "orderType": "DEVICE_TRADE_IN", "carrier": "UPS", "warehouseId": "WH-TX-RET"}
    domain(2 * H + s, "domain.fulfillment.events", "fulfillment", "SHIPMENT_LABEL_CREATED", ful)
    domain(26 * H + s, "domain.fulfillment.events", "fulfillment", "TRADEIN_KIT_SHIPPED", ful)
    domain(10 * D + s, "domain.fulfillment.events", "fulfillment", "TRADEIN_DEVICE_RECEIVED", ful)
    domain(10 * D + 1 * H + s, "domain.fulfillment.events", "fulfillment", "TRADEIN_INSPECTION_STARTED", ful)
    domain(10 * D + 20 * H + s, "domain.fulfillment.events", "fulfillment", "TRADEIN_INSPECTION_PASSED",
           {**ful, "inspection": {"grade": "A"}})
    flowable(10 * D + 21 * H + s, "ACTIVITY_STARTED", "tradeInMainBpmn", pi, "task_apply_tradein_credit", **tv)
    domain(11 * D + 1 * H + s, "domain.billing.events", "billing", "TRADEIN_CREDIT_APPLIED",
           {"tradeInOrderId": t_id, "orderType": "DEVICE_TRADE_IN", "system": "ENSEMBLE", "creditAmountUsd": 650 - 50 * n})
    flowable(11 * D + 1 * H + 5 * M + s, "PROCESS_COMPLETED", "tradeInMainBpmn", pi, **tv)

events.sort(key=lambda e: e["t"])

expected = {
    "order": {"entityKey": ORDER, "journeyKey": ORDER, "blueprintId": "bp-sales-upgrade-root-order", "milestones": 5},
    "items": [{"entityKey": f"{ORDER}:{li}", "journeyKey": ORDER, "blueprintId": "bp-sales-iphone-upgrade",
               "milestones": 7} for li in ITEMS],
    "tradeIns": [{"entityKey": ti(n + 1), "journeyKey": ti(n + 1), "blueprintId": "bp-tradein-60day", "milestones": 6,
                  "linkedTo": [ORDER, f"{ORDER}:{ITEMS[n]}"]} for n in range(5)],
    "noiseEvents": 2,
    "tradeInsStillOpenAt": "the ORDER_COMPLETED event (t=" + str(30 * H + 31 * M) + "), they close at day 11",
}

out = {
    "description": "Sales upgrade with 5 handsets, each with a 60-day trade-in; order and items driven by Flowable, "
                   "items through fulfilment, provisioning (eSIM) and billing; trade-ins through return, inspection, credit.",
    "replay": "eventTime = base + t seconds; send in t order. Lanes: orders, flowable, fulfilment, provisioning, billing.",
    "expected": expected,
    "events": events,
}
path = Path(__file__).resolve().parents[2] / "samples" / "scenarios" / "sales-5-items-tradein.json"
path.write_text(json.dumps(out, indent=1) + "\n")
print(f"{len(events)} events -> {path}")
