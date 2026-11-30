# ==================================
# Grievance audio storage (S3)
# ==================================
# Recordings (.mp3 / .wav) are uploaded by the app through the Sunbird cloud storage
# SDK (sunbird.storage.*). The app authenticates with an access key/secret you provide
# (grievance_audio_access_key / grievance_audio_secret_key); that IAM user needs S3
# access to this bucket.

data "aws_caller_identity" "current" {}

locals {
  grievance_audio_bucket_name = (
    var.grievance_audio_bucket_name != ""
    ? var.grievance_audio_bucket_name
    : "${var.project_prefix}-grievance-audio-${data.aws_caller_identity.current.account_id}-${var.aws_region}"
  )
}

resource "aws_s3_bucket" "grievance_audio" {
  bucket = local.grievance_audio_bucket_name

  tags = {
    Name = "S3: ${var.project_prefix} grievance audio"
  }
}

resource "aws_s3_bucket_public_access_block" "grievance_audio" {
  bucket                  = aws_s3_bucket.grievance_audio.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_server_side_encryption_configuration" "grievance_audio" {
  bucket = aws_s3_bucket.grievance_audio.id

  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

output "grievance_audio_bucket" {
  description = "S3 bucket holding grievance recordings"
  value       = aws_s3_bucket.grievance_audio.bucket
}
