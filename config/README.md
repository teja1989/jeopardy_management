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
