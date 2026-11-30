/*
 * Jeopardy Engine v2: C4 model (https://c4model.com), the single source of the architecture diagrams.
 * Render with docs/architecture/c4/render.sh (Structurizr CLI + Mermaid CLI in Docker/npx); edit here, never the SVGs.
 * Explained page by page in docs/architecture/c4/README.md.
 */
workspace "Jeopardy" "Tracks every customer order against its SLAs and pages the right team before the customer notices." {

    !identifiers hierarchical

    model {
        ops = person "Operations user" "Watches orders and SLAs, works fallouts in the team work queues (roles READ, WRITE)."
        lead = person "Manager" "Follows the Overview tiles and Insights trends (role READ)."
        admin = person "Jeopardy admin" "Configures workflows, adapters, routing, alert channels and anomaly rules; runs replays (role ADMIN)."
        platform = person "Platform team" "Deploys, operates and sets up topics, lanes, secrets and the schema."

        oms = softwareSystem "Order management (OMS)" "Flowable-based order systems. Publish every order, task and fallout event to MSK source topics (about 40M messages a day, no message key)." "External"
        teams = softwareSystem "Microsoft Teams" "Channels that receive paging cards through incoming webhooks." "External"
        aad = softwareSystem "Azure AD" "Sign-in (OIDC) and the app roles Jeopardy.Read, Jeopardy.Write, Jeopardy.Admin." "External"
        openai = softwareSystem "Azure OpenAI" "Language model behind the assistant. Optional." "External"
        vault = softwareSystem "Vault" "Connection settings and secrets, one AppRole per app." "External"
        monitoring = softwareSystem "Monitoring" "Scrapes metrics, evaluates the alert rules, pages on-call (vendor not chosen; Prometheus and Grafana reference)." "External"

        jeopardy = softwareSystem "Jeopardy" "Follows every order and item through its workflow, judges each milestone against its SLA, places fallouts where the order waits, and alerts the owning team." {
            processor = container "jeopardy-event-processor" "Reads every OMS topic through config-driven lanes, drops noise, maps each event with its adapter, finds the order it belongs to, keeps only what a workflow needs, publishes a compact canonical event keyed by order; archives raw payloads." "Java 21, Spring Boot, Cloud Foundry" {
                laneManager = component "LaneManager" "Starts one consumer group per source topic from topic_lanes; re-reads lanes every 30 s, so a topic is onboarded without a deploy." "Java"
                laneWorker = component "LaneWorker" "Polls one topic's partitions in batches." "Kafka consumer"
                batch = component "BatchProcessor" "Adapt, assign ids and journey keys, write registry links and dead letters, publish and wait for every ack, then commit offsets." "Java"
                adapters = component "Adapters" "Compiled adapter rules from the published config: noise filter, field mapping, PII redaction." "engine-core"
                relevance = component "Relevance filter" "Lets through only what a workflow needs: milestone triggers, fallouts, failures, cancellations, process start and end. Untracked tasks stop here on ENFORCE lanes (counted on MEASURE lanes)." "engine-core Relevance"
                resolver = component "JourneyKeyResolver" "Finds the order: business key first, else walks up Flowable parent processes (depth 6)." "Java"
                publisher = component "CanonicalPublisher" "Publishes canonical events keyed by order." "Kafka producer"
                archive = component "RawArchiveWriter" "Writes redacted raw payloads to ClickHouse after the commit, off the journey path; records gaps when ClickHouse is down." "Java"
                catchUp = component "ArchiveCatchUpWorker" "Re-reads exactly the missed offsets from Kafka once ClickHouse is back." "Java"
                corrRetry = component "CorrelationRetryWorker" "Retries events whose parent process is not known yet (1 s ... every 10 min), then parks them for a person." "Java"
            }
            engine = container "jeopardy-engine" "Applies each canonical event to its order in one MongoDB transaction: milestones, SLA timers in event time, fallouts routed to a team, cases, the read model and an outbox." "Java 21, Spring Boot, Cloud Foundry" {
                consumer = component "JourneyConsumer" "One thread per partition, so each order's events are applied in order. Parks a failing event; pauses on infrastructure failure without committing." "Kafka consumer"
                uow = component "JourneyUnitOfWork" "One MongoDB transaction per event: dedupe on event id, version-checked journey save, timers, side effects, outbox." "Java"
                journeyEngine = component "JourneyEngine" "Pure workflow logic: starts and completes milestones, health (On track, At risk, Breached, Completed), fallout placement. Same code live and in replay." "engine-core, no I/O"
                stores = component "Side-effect stores" "Fallouts with their routed team, jeopardy cases, entity_views (the console's read model, with each order's health)." "engine-store"
                watermark = component "WatermarkTracker" "Global event-time watermark of the journey topic." "Java"
                timers = component "TimerScheduler" "Fires SLA timers that are due behind the watermark, through the same unit of work. Leased." "Java"
                relay = component "OutboxRelay" "Sends committed outbox messages: alerts and live updates to notifications, cross-order signals back to the journey topic. At least once." "Kafka producer"
                analyticsWriter = component "AnalyticsWriter" "Drains analytics rows from the outbox into ClickHouse in batches with deduplication tokens." "Java"
                retry = component "ProcessingRetryWorker" "Retries parked events with back-off." "Java"
                replay = component "ReplayWorker" "Rebuilds orders from their stored events for an approved replay; shows a diff first; never re-pages." "Java"
                publications = component "Publications" "Every published workflow version, read incrementally; an order keeps the version it started on." "Java"
            }
            console = container "jeopardy-console" "The web application: API and React UI, sign-in, live updates, Teams alerts, anomaly rules, Workflow Studio, replay requests, assistant." "Java 21, Spring Boot, React, Cloud Foundry" {
                ui = component "Web UI" "Overview, Orders, Work queues, Insights, admin screens." "React, TypeScript"
                ordersApi = component "Orders API" "Order lists and filters (whole orders by orderHealth), order and item pages, History, Overview tiles; indexed search." "Spring MVC"
                falloutApi = component "Fallouts and routing API" "Work queues, moving fallouts, teams and routing rules, incidents." "Spring MVC"
                insightsApi = component "Insights API" "Trends, bottlenecks, slice explorer, exports." "Spring MVC"
                adminApi = component "Admin API" "Workflow Studio drafts and publishing, integrations, users, anomaly rules, replay jobs (ADMIN only)." "Spring MVC"
                auth = component "Sign-in and roles" "Azure AD OIDC, signed session cookie, READ / WRITE / ADMIN checks on every endpoint." "Spring Security"
                live = component "NotificationFanout and SseHub" "Reads notifications with no consumer group and pushes deltas to open browsers (SSE, 25 s heartbeat)." "Kafka consumer, SSE"
                alerts = component "AlertConsumer and Teams connector" "One shared consumer group, so each card is sent once; retries short Teams outages; dedupes redelivery." "Kafka consumer, HTTPS"
                anomalies = component "AnomalyService" "Runs anomaly rules every 60 s on one instance, including the tracking-break alarms (a step no longer seen, untracked share jumps, orders stalled between steps); pages Teams once when a rule reaches HIGH." "Java"
                assistant = component "Assistant" "Answers questions about orders with tools over the APIs." "Java"
            }
            cli = container "platform-tools" "Command line for the platform team: schema, topics, lanes, config publish, archive backfill, views rebuild, latency bench." "Java 21 CLI"
            journeyTopic = container "jeopardy.journey-events.v1" "Canonical events keyed by order. 96 partitions, 7 days." "AWS MSK topic" "Topic"
            notificationsTopic = container "jeopardy.notifications.v1" "Live updates and paging alerts. 12 partitions, 3 days." "AWS MSK topic" "Topic"
            mongo = container "MongoDB" "Database jeopardy: current state of every order, its events, SLA timers, fallouts, cases, the read model, outbox, configuration, users." "MongoDB 6.0 replica set" "Database"
            clickhouse = container "ClickHouse" "History for dashboards (one row per change, hourly aggregates) and the raw payload archive (180 days). Never on the journey path." "ClickHouse on VMs" "Database"
        }

        # people
        ops -> jeopardy.console.ui "Watches orders, works fallouts" "HTTPS"
        lead -> jeopardy.console.ui "Reads the Overview and Insights" "HTTPS"
        admin -> jeopardy.console.ui "Configures workflows, routing, alerts; runs replays" "HTTPS"
        platform -> jeopardy.cli "Applies topics, lanes, schema; runs backfills" "Shell"
        teams -> ops "Shows paging cards to"

        # OMS in
        oms -> jeopardy.processor.laneWorker "Publishes order, task and fallout events to" "MSK source topics, TLS"

        # processor
        jeopardy.processor.laneManager -> jeopardy.processor.laneWorker "Starts and stops"
        jeopardy.processor.laneManager -> jeopardy.mongo "Reads lanes (topic_lanes)" "MongoDB driver"
        jeopardy.processor.laneWorker -> jeopardy.processor.batch "Hands each batch to"
        jeopardy.processor.batch -> jeopardy.processor.adapters "Maps payloads with"
        jeopardy.processor.batch -> jeopardy.processor.resolver "Finds the order with"
        jeopardy.processor.resolver -> jeopardy.mongo "Reads and writes the process registry" "MongoDB driver"
        jeopardy.processor.batch -> jeopardy.mongo "Parks unresolved events (dead_letters)" "MongoDB driver"
        jeopardy.processor.batch -> jeopardy.processor.relevance "Keeps only what a workflow needs, with"
        jeopardy.processor.relevance -> jeopardy.mongo "Records untracked tasks' last activity (entity_activity) and hourly counts per step trigger (flow_stats)" "MongoDB driver"
        jeopardy.processor.batch -> jeopardy.processor.publisher "Publishes with"
        jeopardy.processor.publisher -> jeopardy.journeyTopic "Writes canonical events keyed by order" "Kafka, TLS"
        jeopardy.processor.batch -> jeopardy.processor.archive "Hands raw payloads to, after the commit"
        jeopardy.processor.archive -> jeopardy.clickhouse "Inserts raw_events" "HTTP"
        jeopardy.processor.catchUp -> jeopardy.clickhouse "Fills archive gaps in" "HTTP"
        jeopardy.processor.corrRetry -> jeopardy.mongo "Retries parked events from" "MongoDB driver"
        jeopardy.processor.adapters -> jeopardy.mongo "Loaded from the published config" "MongoDB driver"

        # engine
        jeopardy.journeyTopic -> jeopardy.engine.consumer "Delivers events, in order per order" "Kafka, TLS"
        jeopardy.engine.consumer -> jeopardy.engine.uow "Applies each event through"
        jeopardy.engine.uow -> jeopardy.engine.journeyEngine "Decides what changed with"
        jeopardy.engine.uow -> jeopardy.engine.stores "Writes, in the same transaction"
        jeopardy.engine.uow -> jeopardy.mongo "One transaction per event: journeys, journey_events, sla_timers, outbox" "MongoDB driver"
        jeopardy.engine.stores -> jeopardy.mongo "fallouts, jeopardy_cases, entity_views" "MongoDB driver"
        jeopardy.engine.journeyEngine -> jeopardy.engine.publications "Uses the workflow versions in"
        jeopardy.engine.publications -> jeopardy.mongo "Reads new config publications" "MongoDB driver"
        jeopardy.engine.watermark -> jeopardy.mongo "Stores the watermark" "MongoDB driver"
        jeopardy.engine.timers -> jeopardy.engine.watermark "Fires only behind"
        jeopardy.engine.timers -> jeopardy.engine.uow "Applies due SLA timers through"
        jeopardy.engine.relay -> jeopardy.mongo "Claims committed outbox messages" "MongoDB driver"
        jeopardy.engine.relay -> jeopardy.notificationsTopic "Publishes alerts and live updates" "Kafka, TLS"
        jeopardy.engine.relay -> jeopardy.journeyTopic "Publishes cross-order signals" "Kafka, TLS"
        jeopardy.engine.analyticsWriter -> jeopardy.mongo "Claims analytics rows from the outbox" "MongoDB driver"
        jeopardy.engine.analyticsWriter -> jeopardy.clickhouse "Inserts history rows, deduplicated" "HTTP"
        jeopardy.engine.retry -> jeopardy.engine.uow "Re-applies parked events through"
        jeopardy.engine.replay -> jeopardy.engine.journeyEngine "Rebuilds orders with"
        jeopardy.engine.replay -> jeopardy.mongo "Reads replay jobs and stored events; applies approved results" "MongoDB driver"

        # console
        jeopardy.console.ui -> jeopardy.console.ordersApi "Calls" "JSON/HTTPS"
        jeopardy.console.ui -> jeopardy.console.falloutApi "Calls" "JSON/HTTPS"
        jeopardy.console.ui -> jeopardy.console.insightsApi "Calls" "JSON/HTTPS"
        jeopardy.console.ui -> jeopardy.console.adminApi "Calls" "JSON/HTTPS"
        jeopardy.console.ui -> jeopardy.console.assistant "Asks" "JSON/HTTPS"
        jeopardy.console.ui -> jeopardy.console.live "Subscribes to live updates" "SSE"
        jeopardy.console.ui -> jeopardy.console.auth "Signs in through" "HTTPS"
        jeopardy.console.auth -> aad "Authenticates users and reads roles with" "OIDC"
        jeopardy.console.ordersApi -> jeopardy.mongo "Reads entity_views, journeys, journey_events" "MongoDB driver"
        jeopardy.console.falloutApi -> jeopardy.mongo "Reads and moves fallouts; edits teams and rules" "MongoDB driver"
        jeopardy.console.insightsApi -> jeopardy.clickhouse "Queries history" "JDBC"
        jeopardy.console.adminApi -> jeopardy.mongo "Drafts and publishes config; replay jobs; users" "MongoDB driver"
        jeopardy.console.assistant -> openai "Sends questions and tool results to" "HTTPS"
        jeopardy.console.assistant -> jeopardy.console.ordersApi "Looks orders up through"
        jeopardy.notificationsTopic -> jeopardy.console.live "Delivers live updates" "Kafka, TLS"
        jeopardy.notificationsTopic -> jeopardy.console.alerts "Delivers paging alerts" "Kafka, TLS"
        jeopardy.console.alerts -> teams "Posts adaptive cards to" "HTTPS webhook"
        jeopardy.console.alerts -> jeopardy.mongo "Records deliveries (alert_deliveries)" "MongoDB driver"
        jeopardy.console.anomalies -> jeopardy.mongo "Scans entity_views and flow_stats; records anomalies" "MongoDB driver"
        jeopardy.console.anomalies -> teams "Pages once per HIGH rule" "HTTPS webhook"

        # platform tools and shared services
        jeopardy.cli -> jeopardy.mongo "Applies the schema; rebuilds views" "MongoDB driver"
        jeopardy.cli -> jeopardy.journeyTopic "Creates topics" "Kafka admin"
        jeopardy -> vault "Reads settings and secrets at start-up (each app its own AppRole)" "HTTPS"
        monitoring -> jeopardy "Scrapes metrics and health" "HTTPS, port 8080"

        deploymentEnvironment "Production" {
            deploymentNode "AWS" "" "Amazon Web Services" {
                deploymentNode "Amazon MSK" "Kafka cluster owned by the platform team; TLS" "AWS MSK" {
                    containerInstance jeopardy.journeyTopic
                    containerInstance jeopardy.notificationsTopic
                }
            }
            deploymentNode "Cloud Foundry" "Enterprise foundation; rolling deploys with push.sh" "Cloud Foundry" {
                deploymentNode "Space jeopardy-prod" "" "CF space" {
                    deploymentNode "event-processor × 3 (2 GB, CPU autoscaled)" "" "Java buildpack" {
                        containerInstance jeopardy.processor
                    }
                    deploymentNode "engine × 3 (2 GB, 8 consumer threads each, fixed)" "" "Java buildpack" {
                        containerInstance jeopardy.engine
                    }
                    deploymentNode "console × 2 (1.5 GB, autoscaled)" "" "Java buildpack" {
                        containerInstance jeopardy.console
                    }
                }
            }
            deploymentNode "Enterprise MongoDB" "Shared 6.0 replica set; point-in-time backups by the DBA team" "MongoDB 6.0" {
                containerInstance jeopardy.mongo
            }
            deploymentNode "ClickHouse VMs" "" "ClickHouse" {
                containerInstance jeopardy.clickhouse
            }
            deploymentNode "Vault cluster" "" "HashiCorp Vault, KV v2, AppRole" {
                softwareSystemInstance vault
            }
            deploymentNode "Microsoft cloud" "" "Azure, Microsoft 365" {
                softwareSystemInstance aad
                softwareSystemInstance teams
                softwareSystemInstance openai
            }
        }
    }

    views {
        properties {
            "c4plantuml.tags" "true"
            "c4plantuml.legend" "true"
        }

        systemContext jeopardy "1-SystemContext" "Level 1: who uses Jeopardy and which systems it depends on." {
            include *
            autolayout lr
        }
        container jeopardy "2-Containers" "Level 2: the apps and data stores inside Jeopardy and how they connect." {
            include *
            autolayout lr
        }
        component jeopardy.processor "3a-EventProcessor" "Level 3: inside jeopardy-event-processor." {
            include *
            autolayout lr
        }
        component jeopardy.engine "3b-Engine" "Level 3: inside jeopardy-engine." {
            include *
            autolayout lr
        }
        component jeopardy.console "3c-Console" "Level 3: inside jeopardy-console." {
            include *
            autolayout lr
        }
        dynamic jeopardy "4-EventFlow" "Dynamic: one OMS event becomes a breach on screen and a Teams card." {
            oms -> jeopardy.processor "Task completed event on a source topic"
            jeopardy.processor -> jeopardy.mongo "Finds the order (process registry)"
            jeopardy.processor -> jeopardy.journeyTopic "Canonical event, keyed by order"
            jeopardy.processor -> jeopardy.clickhouse "Raw payload archived, after the commit"
            jeopardy.journeyTopic -> jeopardy.engine "Delivered in order for that order"
            jeopardy.engine -> jeopardy.mongo "One transaction: milestone, timers, view, outbox"
            jeopardy.engine -> jeopardy.notificationsTopic "Later: SLA timer fires behind the watermark; breach alert and live update"
            jeopardy.notificationsTopic -> jeopardy.console "Read by the console"
            jeopardy.console -> teams "Paging card to the owning team"
            jeopardy.engine -> jeopardy.clickhouse "History row for Insights, a few seconds later"
            autolayout lr
        }
        deployment jeopardy "Production" "5-Deployment" "Where each container runs in production." {
            include *
            autolayout lr
        }

        styles {
            element "Person" {
                shape person
                background #08427b
                color #ffffff
            }
            element "Software System" {
                background #1168bd
                color #ffffff
            }
            element "External" {
                background #999999
                color #ffffff
            }
            element "Container" {
                background #438dd5
                color #ffffff
            }
            element "Component" {
                background #85bbf0
                color #000000
            }
            element "Database" {
                shape cylinder
            }
            element "Topic" {
                shape pipe
            }
        }
    }
}
