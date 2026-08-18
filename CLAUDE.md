# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project overview

`jdk25demo` is a **JDK 25 + Spring Boot 4.0.2** showcase project (Spring Cloud BOM 2025.1.0). It demonstrates modern JVM/Spring features: virtual threads, structured concurrency, `@HttpExchange` declarative HTTP clients, and the new Spring MVC API versioning. The currently-active feature is the Excel decrypt pipeline on branch `feature/excel-decrypt`.

## Build & run

The project **requires JDK 25**. On this machine the default `java`/`JAVA_HOME` points to JDK 17 (`C:\Program Files\Java\jdk-17.0.8`), so every command must override it. JDK 25 is installed at `C:\Program Files\Java\jdk-25.0.2`.

```bash
# Compile
JAVA_HOME="/c/Program Files/Java/jdk-25.0.2" ./mvnw compile

# Package
JAVA_HOME="/c/Program Files/Java/jdk-25.0.2" ./mvnw package

# Run (replace target/jdk25demo-0.0.1-SNAPSHOT.jar with your artifact)
JAVA_HOME="/c/Program Files/Java/jdk-25.0.2" ./mvnw spring-boot:run
"/c/Program Files/Java/jdk-25.0.2/bin/java" --enable-preview -jar target/jdk25demo-0.0.1-SNAPSHOT.jar
```

- **`--enable-preview` is mandatory at runtime.** Sources are compiled with `--enable-preview` (see `maven-compiler-plugin` in `pom.xml`), producing preview-marked class files (version 69.65535) that refuse to load without the flag.
- **`./mvnw test` currently fails.** The test starter (`spring-boot-starter-webmvc-test`) is commented out in `pom.xml` (lines 42–46), so JUnit/`@SpringBootTest` are not on the test classpath. Only a context-load test exists. Do not rely on `test` as the verification step — use `compile`.
- **Running the web app triggers the Excel runner.** `application.yml` has `excel-decrypt.enabled: true`, so a fresh start attempts the decrypt task and fails fast (missing env vars, see below). To run only the demo endpoints, start with `--excel-decrypt.enabled=false`.
- Server port: 8080.

## Excel decrypt feature (active work)

Package `com.niuma.demo.jdk25demo.excel`. Reads an `.xlsx`, decrypts the phone column (Tencent KMS-derived AES key), writes a plaintext column to CSV. Design doc: `docs/superpowers/specs/2026-08-14-excel-decrypt-design.md`.

### Pipeline architecture (virtual-thread producer-consumer)

```
EasyExcel SAX reader (main thread)
  → ArrayBlockingQueue<RowData> (cap 10000)   ← backpressure, bounded memory
  → N virtual-thread consumers (default 64): KmsAesDecryptor.decryptField()
  → ArrayBlockingQueue<RowData>
  → single virtual-thread CSV writer (UTF-8 with BOM; manual CSV escaping)
```

Key classes: `ExcelDecryptRunner` (CommandLineRunner, gated by `@ConditionalOnProperty("excel-decrypt.enabled")`), `ExcelDecryptProcessor` (pipeline orchestration), `KmsAesDecryptor` (Tencent KMS → Hutool AES), `DecryptConfig` (hardcoded params), `RowData`, `PropUtils`.

Concurrency conventions to preserve when editing (each was a hard-won fix):
- **Shutdown:** poison pill (`RowData` with rowIndex `-1`); consumers exit on pill, writer stops on pill, flushes, closes. One pill per consumer.
- **Writer-failure propagation:** all `queue.put()` were replaced with `queue.offer(row, 1, TimeUnit.SECONDS)` loops that check a shared `AtomicReference<Throwable> writerError`; the writer records its own crash there and back-fills a pill so blocked producers/consumers wake rather than deadlock. Don't reintroduce unconditional `put()`.
- **Re-entrant run:** when `skipExisting=true` (default), existing member IDs are loaded from the output CSV and matching rows are skipped, so a re-run continues where it left off.

### Inputs / credentials (fail-fast)

Required env vars (validated by `PropUtils.getEnvOrThrow`, app aborts if unset):
- `TENCENT_SECRET_ID`, `TENCENT_SECRET_KEY` — Tencent Cloud credentials (KMS region `ap-guangzhou`)
- `secrect` — the KMS-encrypted AES key ciphertext (`DecryptConfig.getKmsSecretStr()`)

Input path is hardcoded in `DecryptConfig` (a WXWork cache file); override per-run with `--excel-decrypt.input="<path>"`. Output path auto-derives as `<input>_解密.csv`. `excel-decrypt.enabled` lives in `application.yml`.

## Demo modules (the "showcase" portion)

- **Virtual threads** — `config/ThreadPoolConfig` exposes `ExecutorService virtualThreadPool` (`Executors.newVirtualThreadPerTaskExecutor()`); `controller/VirtualThreadController` demonstrates pool-based vs manual-created threads.
- **Structured concurrency** — `structuredConcurrency/` services (`OrderService`, `CouponService`) fanned out inside `StructuredTaskScope` in `controller/StructuredConcurrencyController` (`/scope/hello`).
- **HTTP interfaces** — `httpClient/outer/wx/PayClient` is a `@HttpExchange` interface; `controller/HttpExchangeController` (`/http-exchange/wx`) calls it. Note: `config/HttpExchangeConfig` (which would build the `PayClient` proxy) is **entirely commented out** — without it, that endpoint has no backing bean. `httpClient/inner` is an empty placeholder package.
- **API versioning** — `config/ApiConfig` uses Spring MVC's new `ApiVersionConfigurer` (default `v1`, header `X-API-VERSION`); `controller/InterfaceVersionController` has `v1`/`v2` variants of `/version/hello`.

## Development workflow notes

- Components use `@Resource` field injection and Java-doc `@author fanxiaoming` / `@since` headers in Chinese.
- Commit messages follow conventional-commit style (`feat:`, `fix:`) with a Chinese summary.
- This repo uses a subagent-driven-development workflow: specs/plans live in `docs/superpowers/` and per-task briefs/reports in `.superpowers/sdd/`.
- Config `bootstrap.yaml` duplicates `application.yml` server/app settings (legacy, not layered config).