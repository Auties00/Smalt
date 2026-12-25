# The ClusterFuzzLite build image of Smalt's fuzz targets (tools/fuzz/README.md). The OSS-Fuzz JVM base image
# brings an older JDK, so the build installs the Java 26 JDK the targets need and bundles it with the targets.
FROM gcr.io/oss-fuzz-base/base-builder-jvm
RUN echo 'Acquire::Retries "5";' > /etc/apt/apt.conf.d/90smalt-retries \
    && apt-get update && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*
# Downloaded to a file, so that a retry after a failure in the middle starts the archive over.
RUN curl -fsSL --retry 5 --retry-all-errors -o /tmp/maven.tar.gz \
        https://archive.apache.org/dist/maven/maven-3/3.9.9/binaries/apache-maven-3.9.9-bin.tar.gz \
    && tar -xzf /tmp/maven.tar.gz -C /opt \
    && rm /tmp/maven.tar.gz
# A fixed version, checked against the checksum Azul publishes for it (https://api.azul.com/metadata/v1).
RUN curl -fsSL --retry 5 --retry-all-errors -o /tmp/jdk.tar.gz \
        https://cdn.azul.com/zulu/bin/zulu26.32.203-ca-jdk26.0.2.1-linux_x64.tar.gz \
    && echo 'c6b810ca659e3293205444f47ac4af163396fd6d025c51fd5f767e628b2ceede  /tmp/jdk.tar.gz' | sha256sum -c - \
    && mkdir -p /opt/jdk-26 \
    && tar -xzf /tmp/jdk.tar.gz -C /opt/jdk-26 --strip-components=1 \
    && rm /tmp/jdk.tar.gz
ENV SMALT_JDK=/opt/jdk-26
ENV SMALT_MAVEN=/opt/apache-maven-3.9.9
COPY . $SRC/smalt
WORKDIR $SRC/smalt
COPY .clusterfuzzlite/build.sh $SRC/
