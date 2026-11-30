# ==================================
# Leads App ConfigMap
# ==================================
# Non-sensitive configuration for the Spring Boot application.
# DB and ES hostnames point to ExternalName services that
# resolve to the private DB EC2 at ${db_private_ip}.

apiVersion: v1
kind: ConfigMap
metadata:
  name: leads-app-config
  namespace: default
data:
  # PostgreSQL — via ExternalName service "leads-postgres"
  SPRING_DATASOURCE_URL: "jdbc:postgresql://leads-postgres:5432/${db_name}"

  # Redis — in-cluster pod
  SPRING_REDIS_HOST: "redis"
  SPRING_REDIS_PORT: "6379"

  # Elasticsearch — via ExternalName service "leads-elasticsearch"
  ELASTICSEARCH_HOST: "leads-elasticsearch"
  ELASTICSEARCH_PORT: "9200"

  # Webhook Settings
  A2C_WEBHOOK_INITIATE_URL: "${a2c_webhook_url}"
  LEADS_WEBHOOK_ENABLED: "${a2c_webhook_enabled}"

  # Grievance webhook — overrides grievance.webhook.* in application.properties.
  # Keep enabled=false unless you want to post to the URL below.
  GRIEVANCE_WEBHOOK_ENABLED: "${grievance_webhook_enabled}"
  GRIEVANCE_WEBHOOK_URL: "${grievance_webhook_url}"

  # Grievance audio storage (S3). Authenticates with an access key/secret; the key
  # and secret come from the leads-secrets Secret (SUNBIRD_STORAGE_STORAGE_KEY/SECRET).
  SUNBIRD_STORAGE_AUTHTYPE: "ACCESS_KEY"
  SUNBIRD_STORAGE_REGION: "${grievance_audio_region}"
  SUNBIRD_STORAGE_CONTAINER: "${grievance_audio_bucket}"
