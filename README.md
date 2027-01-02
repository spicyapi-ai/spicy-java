<div align="center">

# spicyapi-java

**Official Java SDK for [SpicyAPI](https://spicyapi.ai)** — image, video, audio and text models behind one API.

[Get a key](https://spicyapi.ai) · [Models](https://spicyapi.ai/models) · [Docs](https://spicyapi.ai/docs) · [Status](https://status.spicyapi.ai)

</div>

---

One endpoint in front of 142 model families across 214 callable endpoints, billed in USD per request
rather than in credits. Media generation is asynchronous and quotable before you spend; text models
speak the OpenAI, Anthropic and Gemini wire formats.

```xml
<dependency>
  <groupId>ai.spicyapi</groupId>
  <artifactId>spicyapi-java</artifactId>
  <version>0.4.0</version>
</dependency>
```

Requires **Java 17+**. One dependency: **Jackson** (`com.fasterxml.jackson.core:jackson-databind`),
**2.12 or newer** — that is the release where records became mappable, and the types here are
records. Jackson is declared as a plain compile dependency, not `optional` and not shaded, so
whichever version your project already has wins.

On the module path the client is `ai.spicyapi`, pinned in the manifest rather than derived from the
JAR file name.

## Generate something

```java
SpicyClient client = SpicyClient.builder().apiKeyFromEnvironment().build();  // SPICY_API_KEY

CreateTaskRequest request = CreateTaskRequest.of(
        "MODEL_ID_FROM_CATALOG",                      // copy a real id from listModels()
        Map.of("prompt", "a lantern in fog"));

TaskQuote quote = client.quote(request);              // free; reserves nothing
System.out.println("this will cost at most " + quote.maxCharge());

TaskRecord task = client.run(                         // createTask + waitForTerminal
        request.withQuote(quote), UUID.randomUUID().toString());

if (!task.succeeded()) {
    System.err.println(task.taskId() + " ended " + task.state() + ": " + task.errorMessage());
}
task.outputText().ifPresent(System.out::println);     // some endpoints answer in text, not files
for (TaskAsset asset : task.assets()) {
    asset.url().ifPresent(System.out::println);
}
```

Build the input from that model's own `inputSchema` — every model has different fields, and
`listModels(ModelFilter.all().withIncludeSchema(true))` returns them.

**Check `outputText()` before walking `assets()`.** Transcription and similar endpoints put the
whole result in the text field and return no files at all; a client that only looks for files
reports a perfectly successful task as having produced nothing. A transcription that reports timing
also has `transcript()`: the detected language, per-word start and end times and, for multichannel
audio, one entry per channel. Use `segments()` for timed phrases. For embedding tasks,
`task.output().embeddings().data()` provides each vector and its input index.

A layer decomposition returns a base image followed by transparent layers. Each asset's `layer()`
holds its `zIndex` and, when `positioned()`, the `boundingBox` that places it on the base; stack them
by ascending `zIndex` to rebuild the picture.

## Start from a local file

Image-to-video generation and image editing need your material on our side first. Upload returns a
`spicy://` URI; that is what goes into the input. A publicly reachable HTTPS URL can go in directly
and needs no upload at all.

```java
UploadedFile uploaded = client.uploadFile(Path.of("/path/to/reference.png"));
// uploaded.uri() -> "spicy://f/fil_..."

TaskRecord task = client.run(
        CreateTaskRequest.of("MODEL_ID_FROM_CATALOG",
                Map.of("image", uploaded.uri(), "prompt", "slow dolly in")),
        UUID.randomUUID().toString());
```

`uploadFile` is the three steps in one call. They are also public, for bytes that are streamed from
somewhere else:

```java
UploadTicket ticket = client.createUploadUrl(UploadContentType.IMAGE_PNG, data.length);
client.putUploadBytes(ticket, data);                  // goes to object storage, not to the API
UploadedFile file = client.commitUploadedFile(ticket.fileId());
```

Two things about the middle step fail opaquely if you reimplement it. The ticket's headers are part
of what the presigned URL signed, so they are forwarded **unchanged** — drop one, rename one or
helpfully add one and storage answers 403. And no SpicyAPI key is attached: the URL is itself the
grant, and it points at storage rather than at us.

Images can be up to 10 MiB. Audio, video, reference documents and 3D models are limited to
90 MiB. The SDK recognizes GLB, OBJ, FBX and STL files by extension. LoRA weights can be up to
2 GiB. The client rejects oversized files before requesting an upload ticket. Documents —
PDF, Word, Excel, PowerPoint, Keynote, Pages, Numbers, plain text and Markdown — are for models whose
schema asks for a reference file, and `uploadFile` infers their type from the extension like any
other. A `.safetensors` file is sent as `application/octet-stream`
(`UploadContentType.APPLICATION_OCTET_STREAM`); the commit checks that it is a complete safetensors
file, and its URI goes in `loras[].path`. `uploadFile` streams from disk rather than reading the file
into memory, but a file that size still needs a longer `uploadTimeout` than the 10-minute default
unless the link sustains about 30 Mbps.

## Asset library

An upload's `spicy://f/` URI lasts one day. Files you use again and again — a character portrait, a
style reference, a voice sample — belong in the asset library instead: each saved file gets a stable
`uri` of the form `spicy://a/<id>` that works in any media field of model inputs sent with keys of
the same workspace, until it is deleted. The library never hands out a public or permanent link.

The key decides the library. A key created in your personal workspace reaches your personal library;
a key created in a team workspace, by any member, reaches that team's shared library and never
anyone's personal one. With a team key, what may change follows the current role of the member who
created it: owner and admin can save, rename, favorite and delete anything; developer can save, and
rename, favorite or delete what they saved; billing and readonly can only read and use assets.

```java
SpicyAssets assets = client.assets();

// Save the first output of one of your successful tasks (with a team key, one of the team's).
// fromUrl(...) and fromUpload(fileId) work the same way. The required Idempotency-Key is added
// for you; pass your own as a second argument to replay a save after an uncertain response.
Asset hero = assets.create(CreateAssetRequest.fromTaskOutput("job_...", 0).withName("Hero portrait"));

// Or upload a local file and save it in one call; the name defaults to the file name.
Asset voice = assets.uploadFile(Path.of("voice-sample.wav"));

// Later, in any request: the uri goes where the model's schema expects a file.
Map<String, Object> input = Map.of("prompt", "Slow push-in, light rain", "image_url", hero.uri());

// Every saved image, newest first, across all pages. Breaking out of the loop stops the fetching.
for (Asset asset : assets.listAll(AssetFilter.all().withKind(AssetKind.IMAGE).withSearch("portrait"))) {
    System.out.println(asset.uri() + " " + asset.name() + " " + asset.bytes());
}
```

| Method | Returns |
| --- | --- |
| `assets().create(request)` / `create(request, idempotencyKey)` | The saved asset: `id`, `uri`, `name`, `kind`, `bytes`, `favorite`, `model`, `previewUrl`, ... |
| `assets().uploadFile(path)` / `uploadFile(path, name)` / `uploadFile(path, contentType, name)` | Uploads with `uploadFile`, then saves; the saved asset |
| `assets().list(filter)` | One `AssetPage`: `items()`, `nextCursor()` (absent on the last page), `hasMore()` |
| `assets().listAll(filter)` | A lazy `Iterable<Asset>` over every matching asset |
| `assets().get(id)` | One asset with a fresh `previewUrl` |
| `assets().update(id, name, favorite)` | The updated asset; pass `null` for what should not change |
| `assets().delete(id)` | `AssetDeleted`; the `uri` stops working at once |
| `assets().usage()` | `AssetUsage`: `scope()` (which library, role, `canWrite`, `canTopUp`), plan, what is stored, limits |
| `assets().characters().list(filter)` / `listAll(filter)` | Characters, newest first: `id`, `name`, `note`, `cover`, `assets` (the images in order), `count` |
| `assets().characters().get(id)` | One character with its images in order |

`AssetFilter` takes `withKind`, `withSources`, `withSearch` (sent as `q`), `withFavorite`,
`withCollectionId`, `withEntityId`, `withSort`, `withCursor` and `withLimit`.

- An asset id may be the bare `ast_...` id or the `spicy://a/...` reference. A blank one is refused
  locally, before any request.
- `withFavorite(true)` lists only favorites and `withFavorite(false)` only the assets that are not;
  `false` is sent, `null` leaves the filter out.
- `AssetSort` is `RECENT` (the default, newest first), `OLDEST`, `NAME` or `SIZE`;
  `AssetSort.fromWireValue` refuses anything else. A `nextCursor` only works with the sort it came
  from; sending it with another one fails with `400`, which is thrown as it is and not retried.
  `listAll` keeps your filter and sort on every page.
- `update` sends only the fields you pass, so a favorite toggle leaves the name alone; passing
  neither is refused locally.
- Saving the same task output, upload or URL again returns the asset you already have.
- `previewUrl` is a private preview signed for at most 20 minutes. Show it; store `uri`.
- Storage unlocks with the owner's lifetime top-ups, and the owner's personal and team libraries
  share one allowance. `usage()` reports the whole allowance; with a team key whose creator is not
  the owner, `scope().canTopUp()` is false and `lifetimeTopup()` and `topupToNextTier()` are empty.
- A refused call throws `SpicyApiException` with a `reason()`: `asset_library_locked`,
  `asset_library_full` and `asset_file_too_large` (400, plan limits; read `usage()` for the
  numbers), `asset_daily_limit` (429, resets at 00:00 UTC, with `retryAfter()`),
  `asset_storage_full` (503, temporary), `asset_permission_denied` (403, the team role does not
  allow this change) and `asset_workspace_forbidden` (403, this key cannot reach that library, for
  example because its creator left the team). `assetErrorReason()` maps the value onto
  `AssetErrorReason`, which matches the contract; `reason()` carries any other value the server
  sends unchanged, so keep a default branch. A daily-limit refusal is thrown at once rather than
  after waiting out the request budget: its `Retry-After` runs until midnight UTC.

```java
try {
    assets.create(CreateAssetRequest.fromUrl("https://example.com/still.png"));
} catch (SpicyApiException failure) {
    if (failure.assetErrorReason().orElse(null) == AssetErrorReason.ASSET_LIBRARY_FULL) {
        AssetUsage usage = assets.usage();
        System.out.println("Full on " + usage.tier().name() + "; next plan: "
                + usage.next().map(AssetPlan::name).orElse("none"));
    } else {
        throw failure;
    }
}
```

### Favorites, folders and characters

Every asset has a `favorite` flag; in a team library everyone sees the same favorites. Folders
(collections in the API) and characters are created and arranged on the Assets page of the web app;
the API reads them. Each asset also carries `model` and `modelName`, the model that generated it
(empty strings for uploads and links).

```java
// Mark a favorite, then list only favorites in one folder, A to Z.
assets.update(hero.uri(), null, true);
AssetPage page = assets.list(AssetFilter.all()
        .withFavorite(true).withCollectionId("col_...").withSort(AssetSort.NAME));

// A character is a named, ordered set of images. Put its images, in order, into the model's
// reference image field (getModel shows which field takes a list of images).
AssetCharacter mia = assets.characters().get("ety_...");
List<String> references = mia.uris();                     // ["spicy://a/ast_...", ...]
```

An unknown folder, and an unknown character, both fail with `404`. Characters used to be called
personas: existing `spicy://p/<id>` references keep resolving to the same images, in your personal
library only; new code should use the `spicy://a/` references a character lists.

See the asset library guide:
[organizing](https://docs.spicyapi.ai/docs/media#asset-library-organize) and
[characters](https://docs.spicyapi.ai/docs/media#asset-library-characters).

## Keep the result for less time

Outputs and stored request text are kept for whatever the account is configured for. One task can
ask for less:

```java
TaskRecord task = client.run(request, idempotencyKey, Duration.ofHours(1));
task.retention().outputsExpireAt();                   // what was actually applied
```

It only ever shortens. The service keeps the smallest of your value, the account setting and the
platform maximum, so a request can never buy back a longer window than the account allows.
`Duration.ZERO` is a real value: the outputs go as soon as the task reaches a terminal state.

**The platform's ceiling is not checked here, on purpose.** It is the service's number, and a copy
of it in this client would be a constant that goes stale in silence — it would start refusing a
window the platform had already begun accepting. An oversized value is clamped rather than
rejected, which is why `retention()` on the record, not the number you sent, is what was applied.

`retryTask` takes no retention of its own: a retry inherits its source task's, so one task family
never ends up with two different expiry times.

## Balance, usage and history

Three read-only calls, all free:

```java
Balance balance = client.getBalance();                          // account-wide
UsageReport usage = client.getUsage(                            // this key only
        LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 20));  // [from, to)
TaskPage page = client.listTasks(TaskFilter.all().withState(TaskState.FAILED));
```

**A balance is a budget indicator, not an admission decision.** Part of it can be grant money fenced
to particular models, and part can be approved credit rather than cash — `balance.fundingSources()`
is the breakdown, and an empty `modelSlugs` on a grant means *every* model, not none. The exact
answer for one exact request is `quote()`, which runs the same admission rules and reserves nothing.

**Usage is for reconciliation, not for progress.** It counts settled charges only, so a period
still running always reads low; late settlement can change a past day; and it carries its own
account-wide rate limit whose limiter fails closed, so polling it can lock every key on the account
out of its own reporting. Follow one task with `waitForTerminal` instead.

`listTasks` is scoped to the calling key — sibling keys and console generations are not in it — and
returns metadata only. Walk the pages by moving the cursor and changing nothing else:

```java
TaskFilter filter = TaskFilter.all().withRange(from, to);   // pin the dates before walking
TaskPage page = client.listTasks(filter);
while (true) {
    page.items().forEach(...);
    if (!page.hasMore() || page.nextCursor() == null) break;
    page = client.listTasks(filter.withCursor(page.nextCursor()));
}
```

Pinning `from` and `to` matters for any walk that can cross midnight UTC. Left unset, the service
recomputes its default window — `to` is tomorrow in UTC — for every request, so a walk that starts
at 23:59 and continues at 00:01 asks two different questions and splices the answers together.
Nothing reports that: the pages arrive, the loop ends, and the result is quietly wrong.

## Callbacks

Set `callBackUrl` on the request and the terminal record is delivered to you. Verify it before you
believe it:

```java
CallbackSignatureVerifier verifier =
        new CallbackSignatureVerifier(System.getenv("SPICY_WEBHOOK_SECRET"));

byte[] body = request.getInputStream().readAllBytes();   // the raw bytes, never re-serialized
WebhookDelivery delivery = verifier.verify(body, request::getHeader);
delivery.task().ifPresent(record -> { /* the same record getTask returns */ });
```

Three ways this goes wrong, all of which the class avoids: re-serializing the body before verifying
(`readValue` then `writeValueAsString` changes the bytes, and the digest never matches again),
comparing signatures with `equals` (it returns on the first differing byte, which is a measurable
timing difference), and skipping the freshness check (a valid signature stays valid forever, so a
captured delivery can be replayed).

Deliveries are retried. Deduplicate on `delivery.deliveryId()`.

The class is named for the scheme it implements: the `callBackUrl` signature, with its three
`X-Webhook-*` headers. It is not a general-purpose webhook verifier, and a delivery signed under
some other scheme is rejected here as a mismatch.

## Errors

Every failure is a `SpicyException`, which is sealed, so a `switch` over the taxonomy is exhaustive:

| Type | Means |
| --- | --- |
| `SpicyApiException` | the service answered, and the answer was no |
| `SpicyProtocolException` | something answered, but not with our envelope — a proxy, a captive portal, a wrong base URL |
| `SpicyTransportException` | no usable answer: DNS, TLS, a dropped connection |
| `SpicyTimeoutException` | a local request budget elapsed. Outcome unknown, not "did not happen" |
| `SpicyWaitTimeoutException` | polling gave up. The task is still running and still billable; the exception carries its id |
| `SpicyUploadException` | object storage refused the presigned PUT |
| `SpicyWebhookException` | an inbound delivery was not authentic, fresh and well-formed |

Branch on `businessCode()`, never on the message — messages are prose, they are translated, and
they are not part of the contract. **HTTP 503 is shared by three different business codes**, so the
status alone cannot tell you what to do:

| Code | Meaning | What to do |
| --- | --- | --- |
| `40003` | uploaded bytes do not match their ticket | start over from a fresh ticket; committing again cannot fix it |
| `40004` | no deployment serves that parameter combination | change the parameter named in the message |
| `40201` | insufficient balance | add funds, then submit again |
| `40202` | a spending limit on the key or account is used up | raise the limit or wait for it to reset |
| `40301` | this key is limited to other models | allow the model on the key, or use another key |
| `40302` | the calling IP is not on the key's allow list | add the IP, or call from an allowed one |
| `40303` | the service is not available in this region | nothing to retry |
| `40309` | the input reuses an age-gated example file from a model page, and the account has not confirmed that its holder is an adult | confirm it once on the SpicyAPI website (open that model's page and view the blurred example), then resend; or use your own file |
| `40310` | the account has not verified its email address | open the verification link; the same key then works |
| `404` with HTTP `410` | the file existed, but has expired or was deleted; `httpStatus()` tells it from an ordinary `404` | resending does not help: run the task again under a new idempotency key, and download or save outputs before they expire |
| `40901` | the price moved before the task was created | quote again, keep the same idempotency key |
| `409` | with `Retry-After`: an earlier request with this key is still being processed; without: the key belongs to a different request | wait, then resend with the same key; for a genuinely new request use a new key |
| `429` | too many requests | wait for `Retry-After`, then resend with the same idempotency key |
| `42901` | too many tasks running on the account | wait for one to finish, then resend with the same idempotency key |
| `503` | a dependency is briefly unavailable | back off by `Retry-After` |
| `50301` | no usable deployment or price right now | back off, or pick another model |
| `50302` | a synchronous generation failed upstream and was refunded | retry under a **new** idempotency key; the original one replays the failure |

When the failure carries a machine-readable `data.reason` — the asset library's refusals do —
`reason()` returns it verbatim and `assetErrorReason()` maps it; branch on those rather than on the
message.

`remediation()` returns the same advice at runtime, and `describe()` puts status, code, request id,
reason, message and advice on one line for a log record. Quote `requestId()` to support.

The `402` and `403` codes have constants on `SpicyApiException`, such as `INSUFFICIENT_BALANCE` and
`MODEL_NOT_ALLOWED`, and `permissionDenied()` is true for every `403` code. Neither is ever retried
for you: nothing changes until someone acts.

Once an expired file has been cleaned up, it answers a plain `404` instead of HTTP `410`. Read the
task to tell it from a wrong ID: a `contentState()` of `expired` or `purged` means the file is gone.

## When a call fails halfway

An exception does not always mean that nothing was created. Every failed submission carries the key
it was sent with, and every failure after that carries the task ID, so a paid result is never out of
reach:

```java
TaskRecord task;
try {
    task = client.run(request, idempotencyKey);
} catch (SpicyException failure) {
    if (!failure.taskId().isEmpty()) {
        // The task exists and is billed as usual. Read it; do not submit it again.
        task = client.waitForTerminal(failure.taskId());
    } else if (failure.outcomeUnknown()) {
        // It may exist. The same request with the same key returns it instead of a second one.
        task = client.run(request, failure.idempotencyKey());
    } else {
        throw failure;                                // nothing was created
    }
}
```

- `outcomeUnknown()` is `false` only when nothing was sent, or the service confirmed that there is
  nothing to pay for. While it is `true`, keep the key: for 24 hours, with the same API key and the
  same model, input and callback URL, it returns the original task.
- It covers one call. If the resend itself is refused, for example with a `401`, the first task may
  still exist: fix the cause and resend under the same key.
- A `409` with `Retry-After` means that an earlier request with this key is still being processed.
  Wait that long, then resend under the same key.
- `createTask` and `retryTask` fail in the same way, and `waitForTerminal` always carries the task ID.
- An interrupted thread gets a `SpicyTransportException` with the same details, and its interrupt
  flag stays set.

## Two things that will save you money

**Keep one idempotency key per submission.** Reuse it for every resend, including after a timeout.
A lost response does not prove the task was not created — a fresh key turns an unknown outcome into
a second paid task. Pass your own and store it before the call: that is what survives a crash, and
`createTask` retries automatically **only** when you passed one. Without one the client generates a
key, sends the request once, and hands the key back in `SpicyException.idempotencyKey()` if the call
fails.

**A task that succeeds is charged, even if the result disappoints.** `quote()` reserves nothing and
creates nothing, so quote first when the price matters. `createTask` holds
`estimatedCost` and that hold is the ceiling: unused funds come back, and nothing above it is
collected later.

## What this package does not do

**Text models.** They speak the OpenAI, Anthropic and Gemini wire formats — the established Java
clients for those already work against `https://api.spicyapi.ai/v1` with the same key. Duplicating
them here would just be a worse version of something you can already use.

Chat models that read images, video or audio still need this package for one thing: getting a local
file to them. Upload it here and put the returned `spicy://f/…` URI in an `image_url`, `video_url`
or `audio_url` content part. Uploaded images also keep the up-front hold small, and an `audio_url`
part accepts only an uploaded file.

**Client-side applications.** Never ship this key inside an Android app, a desktop binary or
anything else a user can open. Call from your server.

## Development

```bash
mvn -B verify
```

Runs the unit suite against a local `com.sun.net.httpserver` stub, plus the contract drift check.
That check compares `contracts/openapi.yaml` against the published contract at
`https://docs.spicyapi.ai/openapi.yaml` and then re-checks every enum this package hard-codes
against it, because a contract that grows a value without the client growing it does not fail
anywhere — it just rejects the new value locally, silently. It needs no credentials: public
contract, public repository.

## Links

- [Documentation](https://spicyapi.ai/docs)
- [API reference](https://docs.spicyapi.ai/docs/api-reference)

---

<div align="center">
<sub>

Also available in [TypeScript](https://github.com/spicyapi-ai/spicy-sdk) · [Python](https://github.com/spicyapi-ai/spicy-python) · [Go](https://github.com/spicyapi-ai/spicy-go) · [PHP](https://github.com/spicyapi-ai/spicy-php) · **Java**

</sub>
</div>
