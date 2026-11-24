#!/usr/bin/env bash
# kind 클러스터를 지운다.
set -euo pipefail
cd "$(dirname "$0")/../.."
export KUBECONFIG="${PWD}/deploy/k8s/.kubeconfig"
kind delete cluster --name adledger
