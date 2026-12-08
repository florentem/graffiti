# syntax=docker/dockerfile:1

FROM golang:1.27-alpine AS builder

WORKDIR /src

COPY go.mod go.sum ./
RUN go mod download

COPY . .

ARG TARGETARCH
ARG VERSION=dev
# Build a static Go binary without CGO.
RUN ARCH="${TARGETARCH:-$(go env GOARCH)}" && \
    CGO_ENABLED=0 GOOS=linux GOARCH="${ARCH}" \
    go build -trimpath -ldflags="-s -w -X main.version=${VERSION}" -o /out/graffiti-server ./cmd/graffiti-server

# Prepare persistent data directory owned by distroless nonroot uid/gid 65532.
RUN mkdir -p /data && chown 65532:65532 /data

FROM gcr.io/distroless/static-debian12:nonroot

COPY --from=builder /out/graffiti-server /usr/local/bin/graffiti-server
COPY --from=builder --chown=65532:65532 /data /data

ENV GRAFFITI_DATA_DIR=/data \
    GRAFFITI_LISTEN_ADDR=0.0.0.0:8080 \
    GRAFFITI_LOG_LEVEL=info \
    PATH="/usr/local/bin:/usr/bin:/bin"

USER 65532:65532
WORKDIR /data
VOLUME ["/data"]

EXPOSE 8080

ENTRYPOINT ["/usr/local/bin/graffiti-server"]
