# device-management-service

Device inventory and lifecycle management for the IoTMining/IIoTEdge
platform: CRUD, bulk import/export, hardware identity mapping, and
tenant/customer-scoped queries for individual devices.

## Features

- **Device CRUD** (`/api/v1/devices`) with per-device access control via
  `DeviceSecurityEvaluator` (`@deviceSecurity.canAccessDevice`) in addition
  to role-based checks (`ROLE_SUPER_ADMIN`/`ROLE_TENANT_ADMIN`). Reading
  follows the device's sharing settings. Every change (update, state,
  credentials, deletion) is for the device's own tenant or a super admin,
  and others get a 404; bulk operations skip their devices. Updating a
  device (`PUT /{id}`) and its state (`PUT /{id}/state`) also need
  `ROLE_ADMIN` or `ROLE_MANAGER` (403 otherwise). The owner is checked
  again once the device is locked for the change, so a change to a device
  that has just moved to another tenant also answers 404 and is not made.
- **Moving a device** — a super admin saving an existing device with
  another `tenantId` (`POST /api/v1/devices`) moves it, and its hardware
  mappings move with it. A device with streaming settings answers 409
  until streaming is ended (`DELETE /{id}/streaming`). Saving an existing
  device by its id is a change like the others above, and only a super
  admin can give it another tenant.
- **New credentials** (`POST /{id}/credentials/rotate`) change only the
  device's access token.
- **Bulk operations** (`DeviceBulkController`) — bulk create with
  per-item success/failure reporting (`BulkOperationResponse`), bulk
  credential/access-token rotation, all tenant-scoped.
- **Hardware identity mapping** (`/api/v1/devices/{deviceId}/identity`) —
  a device can accumulate multiple hardware identifiers (IMEI/MAC/serial/
  token) over its lifetime (hardware swaps); only one is active at a
  time, and the five most recent former ones are kept as history. Only an
  active mapping keeps a hardware id from other devices; a former one is
  released when another device takes it. Reading follows the device
  itself; changing needs `ROLE_ADMIN` or `ROLE_MANAGER` of the device's
  tenant, or a super admin.
- **Camera onboarding** (`/api/v1/devices/cameras` and
  `/api/v1/devices/{id}/streaming`) — creates a camera with its hardware
  mapping and streaming settings in one step, see [Cameras](#cameras).
- **Query & export** (`DeviceQueryController`/`DeviceQueryService`) —
  filtered listing and CSV export, tenant-scoped.
- **Device profile resolution** — calls device-profile-service via
  OpenFeign (`DeviceProfileClient`) to validate/resolve the profile a
  device is assigned to; a profile-service outage degrades gracefully
  (devices are still returned, just without resolved-profile enrichment)
  rather than failing the whole request.
- **Stateless JWT auth** — `LiteJwtAuthenticationFilter` validates the
  bearer token and builds the `Authentication` from its claims; tokens
  are issued by auth-service and shared across services via a common
  signing secret. `@EnableMethodSecurity` backs every `@PreAuthorize` on
  the controllers above.

## Cameras

| Endpoint | What it does |
|---|---|
| `POST /api/v1/devices/cameras` | Creates a camera (201), or updates it if the tenant already has it (200) |
| `GET /api/v1/devices/{id}/streaming` | The streaming settings of a camera |
| `PUT /api/v1/devices/{id}/streaming` | Adds streaming to an existing device, or changes it |
| `DELETE /api/v1/devices/{id}/streaming` | Ends streaming; the device and its hardware mapping stay |
| `GET /internal/v1/cameras/{id}/streaming` | For services: the record with the encrypted command token |
| `GET /internal/v1/cameras/resolve?groupId=&nodeId=&firmwareId=` | For services: the device behind the camera's own ids, and who may see it |

The first four need `ROLE_ADMIN` or `ROLE_MANAGER` of the camera's tenant,
or a super admin. The internal ones need the header `X-Service-Token` and
accept no other credential.

```json
{
  "firmwareId": "cam-0042",
  "groupId": "site-1",
  "nodeId": "gate-1",
  "commandToken": "example-camera-token-01",
  "name": "Gate",
  "facilityId": "main-building",
  "subStream": true,
  "lanWhep": {"host": "camera-1.local", "port": 8889, "paths": {"main": "live", "sub": "sub"}}
}
```

- `firmwareId`, `groupId` and `nodeId` are required, and so is
  `commandToken` for a camera that has none yet. Left out later, the stored
  token stays.
- `name` and `facilityId` are only used by `POST`.
- A camera belongs to the tenant of its device: its `firmwareId`, and its
  pair of `groupId` and `nodeId`, can each be used by one camera at a time.
  Anything already in use answers 409.
- `lanWhep.host` is a private address or a `.local` name (not
  `localhost.…`). `lanWhep.paths` are 1 to 64 characters: segments of
  letters, digits, `_` or `-`, separated by single `/` (for example `live`
  or `cam/live`).
- `PUT /{id}/streaming` without `commandToken` works only for a device that
  already has streaming settings; otherwise it answers 422 for the token
  before anything else is checked.
- `commandToken` can only be written. It is stored encrypted (AES-256-GCM,
  bound to the device id); answers show just `hasCommandToken`.
- Errors are `application/problem+json` with a stable `code`, and for
  invalid fields a list of `errors` with a `pointer` each.

Two settings switch the camera endpoints on. Without them the service runs
and these endpoints answer 503; with only one of them it does not start.

| Variable | Content |
|---|---|
| `CAMERA_TOKEN_KEY` | 32 random bytes in base64, the key for the command tokens (`openssl rand -base64 32`) |
| `DMS_INTERNAL_TOKEN` | The value expected in `X-Service-Token`, at least 32 characters (`openssl rand -hex 32`) |

The service does not start if the two values are the same, or if the key is
all zero or the example key below.

`src/test/resources/contracts/` holds an example of both internal answers
for the tests of the services that read them. The encrypted token in it
uses the key `00 01 02 … 1f`, which the service refuses as its own key.

## Redis (optional)

The ingestion service remembers in Redis which device a hardware id
belongs to (`hardware_to_uuid::<hardware id>`), and keeps a copy of each
device with its tenant (`device:<device id>`, the id in lower case). This
service deletes the hardware id entries when a mapping is replaced, released,
moved with its device or deleted with it, and the device copy when the device
moves to another tenant or is deleted: after the change is committed, and
once more two seconds later (`dms.identity-cache.second-delete-after`).
Nothing is deleted for a change that is rolled back. A hardware id is deleted
as stored and as the ingestion service trims it (Unicode white space at both
ends). This service never writes these entries.

| Variable | Default |
|---|---|
| `REDIS_HOST` | `localhost` |
| `REDIS_PORT` | `6379` |
| `SPRING_DATA_REDIS_PASSWORD` | none |

Without Redis every change still succeeds. A failed delete is tried twice
more, 10 and 30 seconds after the first attempt
(`dms.identity-cache.retry-after`, default `10s,20s`). Each failed attempt is
counted in `dms.identity.cache.deletes{result="failed"}`. A delete that is
given up, or that finds more than `dms.identity-cache.max-waiting` (default
10000) deletes already waiting, is counted in `result="dropped"`, and the
entry expires on its own. Logs show hardware ids as short fingerprints, which
change when the service restarts. Redis is not part of the health check.

## Errors

Paths that no endpoint has answer 404, and methods an endpoint does not
support answer 405 with an `Allow` header, in the same JSON form as the
other errors of the device endpoints.

## Running locally

Requires local Postgres (`iotmining` database), and optionally Eureka
(`localhost:8761`), Config Server (`localhost:8888`), and
device-profile-service (`localhost:8087`, or override via
`app.services.device-profile.url`) — all are `optional`/graceful, so the
service still boots and serves device CRUD without them.

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Default port: `8055` (overridable via `SERVER_PORT`). JWT verification
requires `JWT_SECRET_KEY_BASE64` to match the key auth-service signs
with; the `dev` profile falls back to the same shared local-dev secret
used across this platform's other services if unset.

## Build

```bash
./mvnw clean verify
```

Runs the full test suite plus SpotBugs/FindSecBugs (see
`spotbugs-exclude.xml` for narrowly-scoped, justified exclusions) and a
JaCoCo coverage report. The JaCoCo *check* gate is currently disabled
(actual coverage is ~23%/29%, well under the platform's usual 85%/65%
default) - the report still runs so real numbers stay visible; see
`pom.xml`'s comment on the `coverage-check` execution.

The integration tests start Postgres in Docker (Testcontainers). Without a
running Docker they are skipped.

Depends on `com.iotmining.common:data`/`:base`/`:utils` from the
separate [`common`](https://github.com/iiotedge/common) repo - build/
install those modules first if they aren't already in your local
`~/.m2`.

## Parent / dependency management

Resolves `iiotedge-parent`/`iiotedge-bom` from GitHub Packages
([`platform-build`](https://github.com/iiotedge/platform-build)) rather
than a local relative-path parent - this repo can be built standalone
with just this checkout (plus `common`, above), no monorepo checkout
required.

## Docker

```bash
./mvnw clean package -DskipTests
docker build -t device-management-service .
docker run -p 8055:8055 device-management-service
```

The image is runtime-only (see `Dockerfile`): the jar is built beforehand
by CI, not inside the image, so quality gates in CI (`mvn verify`) are a
real gate that can't be bypassed by skipping straight to the Docker
build.
