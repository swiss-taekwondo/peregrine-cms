#!/bin/bash

. ./env.sh

echo "Using Docker image: ${DOCKER_IMAGE}"
 
# host.docker.internal = this machine, for the local stkd-author CDN publish endpoint (Docker Desktop defines it
# already; on Linux this line adds it)
docker run -it -p 8080:8080 \
    --add-host=host.docker.internal:host-gateway \
    ${DOCKER_IMAGE}
