# Workflow configuration

The YAML in this folder is the **starting point** for adapters, milestone templates, workflows (blueprints) and order
families. It is reviewed in git and loaded with `platform-tools config publish config/`.

## Which copy wins

**MongoDB takes precedence over these files.** Once an item exists in MongoDB (because it was imported or edited in
Workflow Studio), `config publish` does not overwrite it:

| Situation | What happens |
|---|---|
| Item is in YAML but not in MongoDB | Imported, keeping the YAML version number (workflows are pinned to versions). |
| Item is in both | MongoDB is kept. The YAML change is ignored and reported. |
| `config publish --force` | The YAML is saved as a **new** version on top of MongoDB; nothing is overwritten. |
| Edited in Workflow Studio | Saved as a new version in MongoDB; published by an ADMIN; every publication is audited. |

To bring git in line with what is running, download the active config from Workflow Studio
(`GET /api/v1/admin/configs/export`, ADMIN) and commit it here.

Connection settings (Kafka, MongoDB, ClickHouse) are **not** here: they are in Vault per environment
(`secret/jeopardy/<env>/...`) and change with a `cf restart`, no rebuild.

## Milestone trigger paths

A milestone trigger matches on a path in the event:

| Path | Reads | Example |
|---|---|---|
| `$.eventType`, `$.status`, `$.errorCode`, `$.orderType`, `$.itemType`, ... | the event's standard fields | `$.eventType EQ ORDER_SUBMITTED` |
| `dimensions.x` | a dimension the adapter extracted | `dimensions.donor_carrier EQ VERIZON` |
| `$.a.b...` (any depth) | the whole source event | `$.order.payment.authStatus EQ DECLINED` |
| `@.a...` (alias `$.item.a`) | the line item this event is for | `@.shipment.carrierStatus EQ DELIVERED` |

The engine never receives the source payload. The event processor resolves the nested paths your workflows use and
passes on only those values, after PII redaction: a trigger on a redacted path sees `***REDACTED***`. A path that is
not valid JSONPath is refused at publish. Comparisons ignore case; for a list, the first element is compared. The
Studio dry-run uses the same matcher, so what it shows is what production does.

Deploy order when you first use nested paths: the event processor first, then the engine (an older engine ignores the
extra values; an older processor does not send them).
