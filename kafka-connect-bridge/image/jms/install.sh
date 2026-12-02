#!/bin/sh
set -eu

plugin_root=${1:?expected Kafka Connect plugin directory}
downloads=$(mktemp -d)
trap 'rm -rf "$downloads"' EXIT
mkdir -p "$plugin_root"

fetch() {
    curl --fail --silent --show-error --location --connect-timeout 20 \
        --retry 3 --retry-all-errors "$1" --output "$2"
    printf '%s  %s\n' "$3" "$2" | sha256sum -c -
}

install_ibm_mq() {
    direction=$1
    version=$2
    artifact="kafka-connect-mq-$direction"
    jar="$artifact-$version-jar-with-dependencies.jar"
    fetch "https://github.com/ibm-messaging/$artifact/releases/download/v$version/$jar" "$downloads/$jar" "$3"
    mkdir -p "$plugin_root/$artifact"
    mv "$downloads/$jar" "$plugin_root/$artifact/"
}

install_artemis() {
    direction=$1
    version=4.22.0
    artifact="camel-jms-apache-artemis-$direction-kafka-connector"
    archive="$artifact-$version-package.tar.gz"
    fetch "https://repo.maven.apache.org/maven2/org/apache/camel/kafkaconnector/$artifact/$version/$archive" "$downloads/$archive" "$2"
    tar -xzf "$downloads/$archive" -C "$downloads"
    mv "$downloads/$artifact" "$plugin_root/"
}

install_ibm_mq source 3.1.0 70f9acfee3cda30b948c212783882002bf8ae7cf1a836fa4fa4460bd4d737a54
install_ibm_mq sink 3.1.1 69fd7793f5819fc839192223d2af40b02f2355c0b98108617bd85db0e6d49508
install_artemis source 3e9a00f0094863c3f5a75a7a95e80bc177504eb48a3a272dedaec9b9eb50838a
install_artemis sink 8f2dcf8fee33fbf734322d6b4daa364195955e215a904cb8de244f5524431648
