# Releasing

Versions follow [SemVer](https://semver.org/), derived from Conventional Commits.

## Cutting a release

1. Ensure CI on `main` is green.
2. Open a PR setting `<version>` in `pom.xml` to `X.Y.Z` (`chore(release): vX.Y.Z`) and merge it.
3. Tag the merged bump commit: `git tag -a vX.Y.Z -m "vX.Y.Z" && git push origin vX.Y.Z`.
   Tag only when the preview run of that commit on `main` is green.
4. The `release` workflow runs the gates, builds the artifacts and an SBOM, signs them, and pushes container images to `ghcr.io/no42-org/rrdlift`.
   The image is one manifest list for linux/amd64 and linux/arm64.
   It runs rrdlift, built from the same commit, on a Temurin JRE: `docker run ghcr.io/no42-org/rrdlift:X.Y.Z --help`.
   Stable tags get the image tags `X.Y.Z`, `X.Y` and `latest`.
   It then creates a **draft** GitHub Release with these files attached:
   - `rrdlift_<version>.jar`, the runnable jar (`java -jar`, Java 17 or later)
   - `checksums.txt`
   - `checksums.txt.sigstore.json`
   - `rrdlift-<version>.cdx.json`
   - `rrdlift-<version>-sbom.html`
5. Add curated notes (TL;DR, breaking changes, features, fixes, security and performance, maintenance) and publish: `gh release edit vX.Y.Z --notes-file notes.md --draft=false`.
6. Open a PR setting `<version>` in `pom.xml` to the next minor version with `-SNAPSHOT`, for example `0.2.0-SNAPSHOT` after `0.1.0` (`chore(release): start X.Y.Z-SNAPSHOT`), and merge it.
   Builds from `main` then report a development version, never the released one.

Prerelease tags (`vX.Y.Z-rc1`) are marked as prereleases and never move `latest`.

Every push to `main` publishes a preview image at `ghcr.io/no42-org/rrdlift:rc`.
The `rc` tag is mutable and overwritten on each build.
The same push refreshes the rolling `preview` prerelease with the jar from the latest main commit.

## When the image scan stops a release

The release and preview jobs scan the image before they push it.
A HIGH or CRITICAL finding with a fix available stops the job, and nothing is pushed, signed or released.
A secret that trivy finds in the image stops it too: remove the secret from the image.
An error of trivy itself, such as a failed database download, stops the job the same way: rerun the job, nothing was published.

For a finding:

- Fix the finding on `main`, or accept it with a dated entry and a reason in `.trivyignore`.
- The tag `vX.Y.Z` stays where it is, because tags never move.
- Cut the release again as the next patch version, with its own bump pull request.

## Signing and provenance

Images and `checksums.txt` are signed with cosign keyless signing, using the GitHub OIDC identity of the `release` workflow.
Build provenance is attested with `actions/attest-build-provenance`.

## Verifying signatures

    cosign verify ghcr.io/no42-org/rrdlift:X.Y.Z \
      --certificate-identity-regexp 'https://github.com/no42-org/rrdlift/\.github/workflows/release\.yml@.*' \
      --certificate-oidc-issuer https://token.actions.githubusercontent.com

    cosign verify-blob --bundle checksums.txt.sigstore.json \
      --certificate-identity-regexp 'https://github.com/no42-org/rrdlift/\.github/workflows/release\.yml@.*' \
      --certificate-oidc-issuer https://token.actions.githubusercontent.com \
      checksums.txt

    gh attestation verify <file> --repo no42-org/rrdlift
