# Inputs. Provide them in a `terraform.tfvars` you never commit (see README.md); the
# provider keys can also come from the environment (TF_VAR_neon_api_key, …).

variable "project_id" {
  description = "The Google Cloud project (created by hand, billing attached)."
  type        = string
}

variable "billing_account_id" {
  description = "The billing account the budget alert watches (XXXXXX-XXXXXX-XXXXXX)."
  type        = string
}

variable "region" {
  description = "One region for everything Google-side."
  type        = string
  default     = "europe-west1"
}

variable "environment" {
  description = "staging or production — the backend's CIRAVA_PROFILE; both fail closed on development defaults."
  type        = string
  default     = "staging"
  validation {
    condition     = contains(["staging", "production"], var.environment)
    error_message = "environment must be staging or production."
  }
}

variable "image_tag" {
  description = "The backend image tag to serve (the git commit, built by scripts/build-image.sh)."
  type        = string
}

variable "neon_api_key" {
  description = "Neon API key (console → Account → API keys)."
  type        = string
  sensitive   = true
}

variable "neon_region" {
  description = "Neon region id, chosen near the Cloud Run region."
  type        = string
  default     = "aws-eu-central-1"
}

variable "upstash_email" {
  description = "The Upstash account email (the management API identifies by it)."
  type        = string
}

variable "upstash_api_key" {
  description = "Upstash management API key."
  type        = string
  sensitive   = true
}

variable "upstash_primary_region" {
  description = "Upstash primary region for the global database."
  type        = string
  default     = "eu-central-1"
}

variable "rp_id" {
  description = "The passkey relying-party id: the backend's public host (the *.run.app host until a domain exists)."
  type        = string
}

variable "webauthn_origins" {
  description = "Accepted WebAuthn origins: the https origin plus android:apk-key-hash:<base64url sha256 of the signing certificate>."
  type        = list(string)
}

variable "android_cert_sha256" {
  description = "Signing-certificate SHA-256 fingerprints (AA:BB:…) published in /.well-known/assetlinks.json."
  type        = list(string)
}

variable "email_from_address" {
  description = "The sender address verified in Brevo."
  type        = string
}

variable "push_provider" {
  description = "fcm once the Firebase service account secret has a version; none in staging before that."
  type        = string
  default     = "fcm"
  validation {
    condition     = contains(["fcm", "none"], var.push_provider)
    error_message = "push_provider must be fcm or none."
  }
}

variable "alert_email" {
  description = "Where uptime, dead-letter and budget alerts go."
  type        = string
}
