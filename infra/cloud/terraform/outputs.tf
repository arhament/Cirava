output "service_url" {
  description = "The backend's public https origin: CIRAVA_BACKEND_BASE_URL for the app, and the passkey RP host."
  value       = google_cloud_run_v2_service.backend.uri
}

output "image" {
  description = "The image reference the service and the migration job run."
  value       = local.image
}

output "database_host" {
  description = "Neon host (no credentials)."
  value       = neon_project.cirava.database_host
}

output "migration_job" {
  description = "Run before serving a revision with new migrations: gcloud run jobs execute <this> --region <region> --wait"
  value       = google_cloud_run_v2_job.migrate.name
}

output "secrets_you_provide" {
  description = "Secret Manager ids that need a version from you before the service can start."
  value       = [for k in ["auth-pepper", "email-api-key", "fcm-service-account"] : google_secret_manager_secret.secrets[k].secret_id]
}
