# syntax=docker/dockerfile:1.7
FROM node:22-alpine AS web
WORKDIR /src/web/temp
COPY web/temp/package.json web/temp/package-lock.json ./
RUN npm ci
COPY web/temp ./
RUN npm run build

FROM rust:1-slim AS build
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY crates ./crates
COPY --from=web /src/web/temp/dist ./web/temp/dist
RUN cargo build --locked --release -p cliprelay-server

FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && useradd -r -u 10001 -m relay \
    && install -d -m 700 -o relay -g relay /var/lib/cliprelay
COPY --from=build /src/target/release/cliprelay-server /usr/local/bin/cliprelay-server
USER relay
EXPOSE 8080
ENV CLIPRELAY_PORT=8080 CLIPRELAY_BIND=0.0.0.0 RUST_LOG=cliprelay_server=info
ENTRYPOINT ["/usr/local/bin/cliprelay-server"]
