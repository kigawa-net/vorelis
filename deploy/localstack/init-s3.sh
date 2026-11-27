#!/bin/sh
set -eu

if ! awslocal s3api head-bucket --bucket "$VORELIS_S3_BUCKET" --region "$VORELIS_S3_REGION" 2>/dev/null; then
    awslocal s3 mb "s3://$VORELIS_S3_BUCKET" --region "$VORELIS_S3_REGION"
fi
