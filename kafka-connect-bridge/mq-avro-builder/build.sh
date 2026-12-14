#!/bin/sh
set -eu

ibm_jar=${1:?Usage: build.sh PATH_TO_IBM_MQ_SOURCE_RELEASE_JAR}
module_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)

# Релизный JAR IBM доступен Maven как зависимость provided для компиляции и тестов.
printf '%s  %s\n' '70f9acfee3cda30b948c212783882002bf8ae7cf1a836fa4fa4460bd4d737a54' "$ibm_jar" | sha256sum -c -
mvn --batch-mode -f "$module_dir/pom.xml" org.apache.maven.plugins:maven-install-plugin:3.1.4:install-file \
    -Dfile="$ibm_jar" -DgroupId=com.ibm.eventstreams.connect -DartifactId=kafka-connect-mq-source \
    -Dversion=3.1.0 -Dclassifier=jar-with-dependencies -Dpackaging=jar -DgeneratePom=true
# Собираем JAR builder в target для копирования в каталог плагина.
mvn --batch-mode -f "$module_dir/pom.xml" verify
