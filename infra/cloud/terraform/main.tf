# Cirava hosted environment (docs/adr/0036): one region, every part on a free allowance,
# every secret in Secret Manager, nothing in this file that identifies the deployment.
#
#   Cloud Run (request-based billing, scale to zero) ← this image
#   Neon PostgreSQL 17 + PostGIS (free plan)          ← CIRAVA_DB_*
#   Upstash Redis (free plan, TLS)                    ← CIRAVA_REDIS_URI
#   Firebase Cloud Messaging (free)                   ← CIRAVA_FCM_SERVICE_ACCOUNT_JSON
#   Brevo transactional email (free allowance)        ← CIRAVA_EMAIL_API_KEY
#   Cloud Monitoring uptime check + alerts, a billing budget
#
# Read README.md first: what you must create by hand, what this applies, and the order.

terraform {
  required_version = ">= 1.6"
  required_providers {
    google  = { source = "hashicorp/google", version = "~> 6.0" }
    neon    = { source = "kislerdm/neon", version = "~> 0.9" }
    upstash = { source = "upstash/upstash", version = "~> 1.5" }
  }
}

provider "google" {
  project = var.project_id
  region  = var.region
}

provider "neon" {
  api_key = var.neon_api_key
}

provider "upstash" {
  email   = var.upstash_email
  api_key = var.upstash_api_key
}

locals {
  service    = "cirava-backend"
  secret_ids = ["db-password", "db-migration-password", "redis-uri", "auth-pepper", "email-api-key", "fcm-service-account"]
}

# ---- Google project services ----------------------------------------------------------------

resource "google_project_service" "apis" {
  for_each = toset([
    "run.googleapis.com",
    "artifactregistry.googleapis.com",
    "secretmanager.googleapis.com",
    "monitoring.googleapis.com",
    "logging.googleapis.com",
    "billingbudgets.googleapis.com",
  ])
  service            = each.key
  disable_on_destroy = false
}

# ---- Image registry ---------------------------------------------------------------------------

resource "google_artifact_registry_repository" "images" {
  location      = var.region
  repository_id = "cirava"
  format        = "DOCKER"
  description   = "Cirava backend images"
  cleanup_policies {
    id     = "keep-recent"
    action = "KEEP"
    most_recent_versions { keep_count = 5 }
  }
  cleanup_policies {
    id     = "drop-old"
    action = "DELETE"
    condition { older_than = "2592000s" }
  }
  depends_on = [google_project_service.apis]
}

# ---- Database: Neon (PostgreSQL + PostGIS, free plan) ----------------------------------------

resource "neon_project" "cirava" {
  name       = "cirava-${var.environment}"
  region_id  = var.neon_region
  pg_version = 17
  # The free plan's compute suspends when idle; the first request after a pause pays the cold start.
  history_retention_seconds = 21600
  branch {
    name          = "main"
    database_name = "cirava"
    role_name     = "cirava_migrator"
  }
}

# The least-privileged application role; its grants are applied once by scripts/grant-app-role.sql.
resource "neon_role" "app" {
  project_id = neon_project.cirava.id
  branch_id  = neon_project.cirava.default_branch_id
  name       = "cirava_app"
}

# ---- Cache: Upstash Redis (free plan, TLS) --------------------------------------------------------

resource "upstash_redis_database" "cache" {
  database_name  = "cirava-${var.environment}"
  region         = "global"
  primary_region = var.upstash_primary_region
  tls            = true
  eviction       = true
}

# ---- Secrets ---------------------------------------------------------------------------------------
# Containers only; the versions with values come from the providers above (database, cache) or from
# you (pepper, email key, FCM service account) — see README.md. Nothing secret is in this file.

resource "google_secret_manager_secret" "secrets" {
  for_each  = toset(local.secret_ids)
  secret_id = "cirava-${var.environment}-${each.key}"
  replication {
    auto {}
  }
  depends_on = [google_project_service.apis]
}

resource "google_secret_manager_secret_version" "db_password" {
  secret      = google_secret_manager_secret.secrets["db-password"].id
  secret_data = neon_role.app.password
}

resource "google_secret_manager_secret_version" "db_migration_password" {
  secret      = google_secret_manager_secret.secrets["db-migration-password"].id
  secret_data = neon_project.cirava.database_password
}

resource "google_secret_manager_secret_version" "redis_uri" {
  secret      = google_secret_manager_secret.secrets["redis-uri"].id
  secret_data = "rediss://default:${upstash_redis_database.cache.password}@${upstash_redis_database.cache.endpoint}:${upstash_redis_database.cache.port}/0"
}

# ---- Service account --------------------------------------------------------------------------

resource "google_service_account" "backend" {
  account_id   = local.service
  display_name = "Cirava backend"
}

resource "google_secret_manager_secret_iam_member" "backend_reads" {
  for_each  = google_secret_manager_secret.secrets
  secret_id = each.value.id
  role      = "roles/secretmanager.secretAccessor"
  member    = "serviceAccount:${google_service_account.backend.email}"
}

# ---- Cloud Run: the service ------------------------------------------------------------------

locals {
  image = "${var.region}-docker.pkg.dev/${var.project_id}/${google_artifact_registry_repository.images.repository_id}/backend:${var.image_tag}"

  # The non-secret environment (BackendConfig). Hosted profiles refuse development defaults.
  env_plain = {
    CIRAVA_PROFILE                = var.environment
    CIRAVA_HTTP_BEHIND_TLS        = "true"
    CIRAVA_DB_MIGRATE_ON_START    = "false"
    CIRAVA_DB_JDBC_URL            = "jdbc:postgresql://${neon_project.cirava.database_host}:5432/cirava?sslmode=require"
    CIRAVA_DB_USERNAME            = neon_role.app.name
    CIRAVA_DB_MIGRATION_USERNAME  = neon_project.cirava.database_user
    CIRAVA_DB_POOL_SIZE           = "4"
    CIRAVA_OUTBOX_DISPATCH_INLINE = "true"
    CIRAVA_TELEMETRY_EXPORT       = "false"
    CIRAVA_WEBAUTHN_RP_ID         = var.rp_id
    CIRAVA_WEBAUTHN_ORIGINS       = join(",", var.webauthn_origins)
    CIRAVA_ANDROID_CERT_SHA256    = join(",", var.android_cert_sha256)
    CIRAVA_EMAIL_PROVIDER         = "brevo"
    CIRAVA_EMAIL_FROM_ADDRESS     = var.email_from_address
    CIRAVA_EMAIL_FROM_NAME        = "Cirava"
    CIRAVA_PUSH_PROVIDER          = var.push_provider
    # Request-billed Cloud Run bills an open WebSocket as one long request; the phone polls the snapshot instead (docs/adr/0039).
    CIRAVA_REALTIME_MODE          = "poll"
  }

  # The serving container never migrates, so it never sees the migration role's password;
  # only the migrate job does (docs/security/phase-11-review.md).
  env_secret = {
    CIRAVA_DB_PASSWORD              = "db-password"
    CIRAVA_REDIS_URI                = "redis-uri"
    CIRAVA_AUTH_PEPPER              = "auth-pepper"
    CIRAVA_EMAIL_API_KEY            = "email-api-key"
    CIRAVA_FCM_SERVICE_ACCOUNT_JSON = "fcm-service-account"
  }
  env_secret_job = merge(local.env_secret, { CIRAVA_DB_MIGRATION_PASSWORD = "db-migration-password" })
}

resource "google_cloud_run_v2_service" "backend" {
  name                = local.service
  location            = var.region
  ingress             = "INGRESS_TRAFFIC_ALL"
  deletion_protection = false

  template {
    service_account = google_service_account.backend.email
    timeout         = "30s"
    scaling {
      min_instance_count = 0
      max_instance_count = 2
    }
    containers {
      image = local.image
      ports { container_port = 8080 }
      resources {
        limits            = { cpu = "1", memory = "512Mi" }
        cpu_idle          = true # request-based billing: the free allowance; the outbox dispatches inline
        startup_cpu_boost = true
      }
      dynamic "env" {
        for_each = local.env_plain
        content {
          name  = env.key
          value = env.value
        }
      }
      dynamic "env" {
        for_each = local.env_secret
        content {
          name = env.key
          value_source {
            secret_key_ref {
              secret  = google_secret_manager_secret.secrets[env.value].secret_id
              version = "latest"
            }
          }
        }
      }
      startup_probe {
        http_get { path = "/health/live" }
        initial_delay_seconds = 5
        period_seconds        = 5
        failure_threshold     = 12
      }
      liveness_probe {
        http_get { path = "/health/live" }
        period_seconds = 30
      }
    }
  }

  depends_on = [google_secret_manager_secret_iam_member.backend_reads, google_project_service.apis]
}

# The API is public by design: every route decides for itself (sessions, rate limits, evaluator).
resource "google_cloud_run_v2_service_iam_member" "public" {
  name     = google_cloud_run_v2_service.backend.name
  location = google_cloud_run_v2_service.backend.location
  role     = "roles/run.invoker"
  member   = "allUsers"
}

# ---- Cloud Run: the migration job (`backend migrate`, run deliberately before a new revision) ----

resource "google_cloud_run_v2_job" "migrate" {
  name                = "${local.service}-migrate"
  location            = var.region
  deletion_protection = false
  template {
    template {
      service_account = google_service_account.backend.email
      max_retries     = 0
      containers {
        image = local.image
        args  = ["migrate"]
        dynamic "env" {
          for_each = local.env_plain
          content {
            name  = env.key
            value = env.value
          }
        }
        dynamic "env" {
          for_each = local.env_secret_job
          content {
            name = env.key
            value_source {
              secret_key_ref {
                secret  = google_secret_manager_secret.secrets[env.value].secret_id
                version = "latest"
              }
            }
          }
        }
      }
    }
  }
  depends_on = [google_secret_manager_secret_iam_member.backend_reads]
}

# ---- Alerting ------------------------------------------------------------------------------------

resource "google_monitoring_notification_channel" "email" {
  display_name = "Cirava on-call email"
  type         = "email"
  labels       = { email_address = var.alert_email }
}

resource "google_monitoring_uptime_check_config" "ready" {
  display_name = "cirava-backend ready"
  timeout      = "10s"
  period       = "300s"
  http_check {
    path         = "/health/ready"
    port         = 443
    use_ssl      = true
    validate_ssl = true
  }
  monitored_resource {
    type   = "uptime_url"
    labels = { project_id = var.project_id, host = trimprefix(google_cloud_run_v2_service.backend.uri, "https://") }
  }
}

resource "google_monitoring_alert_policy" "down" {
  display_name = "Cirava backend not ready"
  combiner     = "OR"
  conditions {
    display_name = "uptime check failing"
    condition_threshold {
      filter          = "metric.type=\"monitoring.googleapis.com/uptime_check/check_passed\" AND resource.type=\"uptime_url\" AND metric.label.check_id=\"${google_monitoring_uptime_check_config.ready.uptime_check_id}\""
      comparison      = "COMPARISON_GT"
      threshold_value = 1
      duration        = "600s"
      aggregations {
        alignment_period     = "300s"
        per_series_aligner   = "ALIGN_NEXT_OLDER"
        cross_series_reducer = "REDUCE_COUNT_FALSE"
        group_by_fields      = ["resource.label.*"]
      }
    }
  }
  notification_channels = [google_monitoring_notification_channel.email.id]
}

# A dead-lettered outbox event is a wake-up that will never be delivered by itself: a person looks.
resource "google_logging_metric" "dead_letters" {
  name   = "cirava_outbox_dead_lettered"
  filter = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"${local.service}\" AND jsonPayload.message:\"outbox.dead_lettered\""
  metric_descriptor {
    metric_kind = "DELTA"
    value_type  = "INT64"
  }
}

resource "google_monitoring_alert_policy" "dead_letters" {
  display_name = "Cirava outbox dead letters"
  combiner     = "OR"
  conditions {
    display_name = "any dead-lettered event"
    condition_threshold {
      filter          = "metric.type=\"logging.googleapis.com/user/${google_logging_metric.dead_letters.name}\" AND resource.type=\"cloud_run_revision\""
      comparison      = "COMPARISON_GT"
      threshold_value = 0
      duration        = "0s"
      aggregations {
        alignment_period   = "300s"
        per_series_aligner = "ALIGN_SUM"
      }
    }
  }
  notification_channels = [google_monitoring_notification_channel.email.id]
}

# ---- Budget: the free-first constraint, enforced by an email before the first dollar ----

resource "google_billing_budget" "free_first" {
  billing_account = var.billing_account_id
  display_name    = "Cirava free-first"
  budget_filter {
    projects = ["projects/${data.google_project.this.number}"]
  }
  amount {
    specified_amount {
      currency_code = "USD"
      units         = "5"
    }
  }
  threshold_rules { threshold_percent = 0.2 }
  threshold_rules { threshold_percent = 1.0 }
  all_updates_rule {
    monitoring_notification_channels = [google_monitoring_notification_channel.email.id]
    disable_default_iam_recipients   = false
  }
  depends_on = [google_project_service.apis]
}

data "google_project" "this" {
  project_id = var.project_id
}
