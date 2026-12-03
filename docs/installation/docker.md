# Docker

Use Docker to run one standalone ContextCrate instance from the published container image.

## Prerequisites

- Docker Engine or Docker Desktop
- A persistent Docker volume
- A strong initial administrator password

## Run

```bash
docker volume create contextcrate-data

docker run --name contextcrate --detach \
  --publish 8080:8080 \
  --volume contextcrate-data:/app/data \
  --env CONTEXTCRATE_ADMIN_PASSWORD=change-me \
  ghcr.io/wenisch-tech/contextcrate:latest
```

Open `http://localhost:8080` and sign in as `admin@contextcrate.local` with the password supplied in `CONTEXTCRATE_ADMIN_PASSWORD`.

Use `CONTEXTCRATE_ADMIN_EMAIL` to select a different initial administrator email. The initial credentials only establish the administrator account; protect them as deployment secrets.

## Operations

```bash
docker logs --follow contextcrate
docker stop contextcrate
docker start contextcrate
```

The container's `/app/data` volume holds the standalone H2 database, filesystem artifacts, Lucene index, and locally downloaded model cache. Back up this volume before upgrades and restore all of it together.

Docker runs the standalone profile only. For a production deployment with independently scalable roles and external backing services, use [Kubernetes](kubernetes.md).

## Image metadata and verification

The images `ghcr.io/wenisch-tech/contextcrate` and `ghcr.io/wenisch-tech/contextcrate-browser` carry [OCI labels and annotations](https://github.com/opencontainers/image-spec/blob/main/annotations.md): title, description, version, source commit, license, documentation and the base image they were built on. They also have a signature, build provenance and a software bill of materials (SBOM). Read the labels with:

```bash
docker pull ghcr.io/wenisch-tech/contextcrate:latest
docker image inspect ghcr.io/wenisch-tech/contextcrate:latest --format '{{json .Config.Labels}}'
```

Labels are only claims: anyone can build an image with the same ones. To confirm that an image was built by this project, verify its signature and attestations. The commands below work the same way for `contextcrate-browser`.

**Signature** ([cosign](https://docs.sigstore.dev/cosign/system_config/installation/) 3 or newer), signed without a long-lived key by the release workflow on `main`:

```bash
cosign verify ghcr.io/wenisch-tech/contextcrate:latest \
  --certificate-identity=https://github.com/wenisch-tech/ContextCrate/.github/workflows/_docker.yml@refs/heads/main \
  --certificate-oidc-issuer=https://token.actions.githubusercontent.com
```

**Build provenance** ([GitHub CLI](https://cli.github.com/)), which shows the repository, commit and workflow that produced the image:

```bash
gh attestation verify oci://ghcr.io/wenisch-tech/contextcrate:latest --repo wenisch-tech/ContextCrate
```

**SBOM** (SPDX 2.3): the operating system and Java packages in the `linux/amd64` image, signed like the provenance. This verifies it and saves it as a file:

```bash
gh attestation verify oci://ghcr.io/wenisch-tech/contextcrate:latest --repo wenisch-tech/ContextCrate \
  --predicate-type https://spdx.dev/Document/v2.3 \
  --format json --jq '.[0].verificationResult.statement.predicate' > sbom.spdx.json
```

Releases published before image signing was introduced have no signature or SBOM.

In deployments, verify and then use the digest (`ghcr.io/wenisch-tech/contextcrate@sha256:...`) printed by these commands, because a tag can move.

### Copying to Harbor or Artifactory

The signature, provenance and SBOM are stored next to the image as OCI referrers. Harbor shows signatures in this format from version 2.15 and Artifactory from 7.133. A plain `docker pull` and `docker push` leaves them behind, and some replication setups do too. Copy the image together with them using [ORAS](https://oras.land/) instead:

```bash
oras cp -r ghcr.io/wenisch-tech/contextcrate:latest registry.example.com/tools/contextcrate:latest
```

To check the provenance of the copy against what was copied with it, add `--bundle-from-oci`:

```bash
gh attestation verify oci://registry.example.com/tools/contextcrate:latest --repo wenisch-tech/ContextCrate --bundle-from-oci
```
