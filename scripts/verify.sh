#!/usr/bin/env bash
set -e

export JAVA_HOME="C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot"
cd "$(dirname "$0")/../server"
./mvnw -q clean verify
