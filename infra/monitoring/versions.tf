terraform {
  required_version = ">= 1.10, < 2"
  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "~> 8.12.0"
    }
  }
}
