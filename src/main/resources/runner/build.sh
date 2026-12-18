#!/bin/sh
# Fixed operator-owned recipe. No task/model-supplied shell fragments are accepted.
set -eu
mkdir -p /tmp/job /tmp/m2
cp -R /source/. /tmp/job/
if [ -d /opt/runner/maven-repository ]; then
  cp -R /opt/runner/maven-repository/. /tmp/m2/
else
  cp -R /cache/. /tmp/m2/
fi
cd /tmp/job || exit 90
export HOME=/tmp
export MAVEN_OPTS='-Xmx384m -Duser.home=/tmp'
if [ "${1:-unit}" = 'integration' ]; then
  mvn -o -B -ntp -Dmaven.repo.local=/tmp/m2 -DargLine=-Xmx512m -Dtest=UsersMeMySqlIntegrationTest,ObservabilityTest test
else
  # ObservabilityTest uses live Redis/Rabbit health indicators and runs in the integration phase.
  mvn -o -B -ntp -Dmaven.repo.local=/tmp/m2 -DargLine=-Xmx512m '-Dtest=*,!ObservabilityTest' package
fi
