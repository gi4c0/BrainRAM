FROM rust:1.97-bookworm AS build
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY migrations migrations
COPY src src
RUN cargo build --release --locked

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 brainram \
    && mkdir /data && chown brainram /data
COPY --from=build /src/target/release/brainram-server /usr/local/bin/brainram-server
USER brainram
ENV DATA_DIR=/data BIND_ADDR=0.0.0.0:8080
EXPOSE 8080
CMD ["brainram-server"]
