# Maven + JDK 17 + one JMeter version (checksum verified).
FROM maven:3.9-eclipse-temurin-17
ARG JMETER_VERSION
ENV JMETER_HOME=/opt/apache-jmeter-${JMETER_VERSION}
RUN set -eu; \
    url="https://archive.apache.org/dist/jmeter/binaries/apache-jmeter-${JMETER_VERSION}.tgz"; \
    curl -fsSL --retry 3 -o /tmp/jmeter.tgz "$url"; \
    expected="$(curl -fsSL --retry 3 "$url.sha512" | awk '{print $1}')"; \
    echo "$expected  /tmp/jmeter.tgz" | sha512sum -c -; \
    tar -xzf /tmp/jmeter.tgz -C /opt; \
    rm /tmp/jmeter.tgz
