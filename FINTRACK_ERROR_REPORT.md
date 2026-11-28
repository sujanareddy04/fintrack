# FinTrack Project Audit & Error Report

**Audit Date:** 2026-11-25  
**Scope:** All 7 Spring Boot / Spring Cloud backend microservices (`eureka-server`, `api-gateway`, `auth-service`, `category-service`, `expense-service`, `report-service`, `transaction-service`), React/Vite `frontend`, and cross-service integration / deployment configuration (`render.yaml`, `.env`, `Dockerfile`s).

---

## 1. Baseline Build, Test & Startup Verification (Before Fixes)

| Module | Compile & Unit Tests | Runtime Startup Verification (Local Profile) |
| :--- | :--- | :--- |
| `eureka-server` | `mvnw test` passed (0 tests exist) | Started & listened on port `9000` (advertises `fintrack-eurekaserver.onrender.com` locally) |
| `api-gateway` | `mvnw test` passed (5/5) | **FAILED TO START** — `IllegalArgumentException: Could not resolve placeholder 'JWT_SECRET' in value "jwt.secret:${JWT_SECRET}"` (`JwtAuthenticationFilter.java:45`) |
| `auth-service` | `mvnw test` passed (17/17) | **FAILED TO START** — `IllegalArgumentException: Could not resolve placeholder 'JWT_SECRET' in value "jwt.secret:${JWT_SECRET}"` (`JwtService.java:20`) |
| `category-service` | `mvnw test` passed (11/11) | Initialized Tomcat (`8082`) & started HikariPool-1 (30s startup window elapsed during DB/Eureka startup) |
| `expense-service` | `mvnw test` passed (2/2) | Initialized Tomcat (`8083`), connected to `localhost:5432/fintrack`, initialized JPA `EntityManagerFactory` |
| `report-service` | `mvnw test` passed (2/2) | Started on port `8085`, connected to `localhost:5432/fintrack`, registered `REPORT-SERVICE` in Eureka (`204`) |
| `transaction-service` | `mvnw test` passed (26/26; `mvnw` missing in service dir) | Started on port `8084`, connected to `localhost:5432/fintrack`, registered `TRANSACTION-SERVICE` in Eureka (`204`), but `application.properties:12` corrupts `INTERNAL_GATEWAY_KEY` |
| `frontend` | `npm run build` passed (`vite build`, 1510 modules) | Builds cleanly; several API/CORS/routing integration mismatches with `api-gateway` & `transaction-service` |

---

## 2. `eureka-server` Findings

### HIGH
1. **Production Render hostname & HTTP port hardcoded as local/default Eureka config**
   - **File & Lines:** `backend/eureka-server/src/main/resources/application.properties:7,10` (cross-ref `render.yaml:5-12,29`)
   - **What:** `eureka.instance.hostname` defaults to `${RENDER_EXTERNAL_HOSTNAME:fintrack-eurekaserver.onrender.com}` instead of `localhost`, and `eureka.client.service-url.defaultZone` is `http://${eureka.instance.hostname}:${server.port}/eureka/`. There are no `local` / `prod` profile files.
   - **Why:** Cloud/Render assumptions were put directly into base `application.properties` without profile separation.
   - **Impact:** Locally it advertises `fintrack-eurekaserver.onrender.com`; on Render (`PORT` dynamic, TLS terminated at `443`), `defaultZone` resolves to `http://<host>:<dynamic-port>/eureka/`. Also `render.yaml` service name `eureka-server` differs from `fintrack-eurekaserver.onrender.com`.
   - **Fix:** Default `eureka.instance.hostname` to `${EUREKA_INSTANCE_HOSTNAME:${RENDER_EXTERNAL_HOSTNAME:localhost}}` in `application.properties` and add `application-prod.properties` with HTTPS port `443` and `https://${eureka.instance.hostname}/eureka/`.

### LOW
2. **Dockerfile casing/build efficiency, missing `.gitignore`, and zero tests**
   - **File & Lines:** `backend/eureka-server/Dockerfile:1,5`, missing `.gitignore` and `src/test/`
   - **What:** Lowercase `as builder`, installs Alpine `maven` + `-DskipTests` instead of `./mvnw`, no `.gitignore`, and no `@SpringBootTest` `contextLoads` test.
   - **Why:** Minimal template setup.
   - **Impact:** Larger build layers, risk of tracking `target/`, no automated context test.
   - **Fix:** Use `AS builder`, add `.gitignore`, and add a `contextLoads` test.

---

## 3. `api-gateway` Findings

### CRITICAL
1. **`JwtAuthenticationFilter` fails to boot when `JWT_SECRET` env var is unset due to nested Spring placeholder resolution**
   - **File & Lines:** `backend/api-gateway/src/main/java/com/spendwise/gateway/filter/JwtAuthenticationFilter.java:45`
   - **What:** `@Value("${jwt.secret:${JWT_SECRET}}")` fails at startup with `Could not resolve placeholder 'JWT_SECRET' in value "jwt.secret:${JWT_SECRET}"`, even when `jwt.secret` is defined in `application-local.properties`.
   - **Why:** Spring's `PropertyPlaceholderHelper.parseStringValue` recursively resolves nested `${JWT_SECRET}` inside the placeholder expression before checking `jwt.secret` or falling back.
   - **Impact:** **`api-gateway` crashes on startup** whenever `JWT_SECRET` is not set as an OS/JVM environment variable (verified in startup run).
   - **Fix:** Change line 45 to `@Value("${jwt.secret:${JWT_SECRET:}}")` (and validate non-blank/Base64/length in `@PostConstruct` or fail cleanly if unconfigured in prod).

2. **Overly broad `/api/auth/` and `/actuator/` whitelists bypass auth on protected endpoints, expose `/api/auth/users/**` & `/actuator/gateway/**`, and allow path-traversal / header spoofing**
   - **File & Lines:** `backend/api-gateway/src/main/java/com/spendwise/gateway/filter/JwtAuthenticationFilter.java:51-55,68-81,152-160`, `backend/api-gateway/src/main/resources/application.properties:51`
   - **What:** `PUBLIC_PATH_PREFIXES` whitelists all of `"/api/auth/"` and `"/actuator/"` using unnormalized `request.getURI().getPath().startsWith(prefix)`:
     - Protected endpoints `GET /api/auth/me`, `PUT /api/auth/profile`, and `POST /api/auth/change-password` bypass gateway JWT validation and do not receive `X-Authenticated-User-Id`.
     - Internal endpoint `GET /api/auth/users/{id}` is publicly reachable without a JWT and gets `X-Internal-Gateway-Key` attached.
     - `/actuator/gateway/routes` and `/actuator/gateway/globalfilters` are exposed without auth.
     - Paths with `..` (e.g. `/api/auth/../categories`) match `startsWith("/api/auth/")` and receive `X-Internal-Gateway-Key` without JWT validation.
     - Public-path header sanitization omits stripping `X-Auth-Username` and `X-Auth-Role`.
   - **Why:** Prefix matching was used instead of exact normalized public paths.
   - **Impact:** Unauthenticated user PII enumeration via `/api/auth/users/{id}`, gateway topology exposure via `/actuator/gateway/**`, path-traversal auth bypass, and header spoofing.
   - **Fix:** Replace `PUBLIC_PATH_PREFIXES` with normalized exact public paths (`/`, `/api/auth/register`, `/api/auth/login`, `/api/auth/forgot-password`, `/api/auth/validate-reset-token`, `/api/auth/reset-password`, `/api/auth/validate`, `/actuator/health`, `/actuator/info`), reject `..` segments, strip `X-Auth-Username` and `X-Auth-Role` on public routes, and remove `gateway` from `management.endpoints.web.exposure.include` (or restrict to `health,info`).

3. **Missing `DedupeResponseHeader` filter causes duplicate `Access-Control-Allow-Origin` CORS headers with `transaction-service`**
   - **File & Lines:** `backend/api-gateway/src/main/resources/application.properties:42-48` (cross-ref `transaction-service` `TransactionController.java:19`, `NotificationController.java:17`)
   - **What:** Gateway enables `globalcors` (`allow-credentials=true`), while `transaction-service` controllers set `@CrossOrigin(origins = "*")`. Gateway lacks `DedupeResponseHeader`.
   - **Why:** Gateway forwards `Origin` and returns both downstream and gateway CORS headers.
   - **Impact:** Browsers reject responses from `/api/transactions/**`, `/api/income/**`, `/api/expenses/**`, and `/api/notifications/**` due to duplicate `Access-Control-Allow-Origin` headers.
   - **Fix:** Add `spring.cloud.gateway.default-filters[0]=DedupeResponseHeader=Access-Control-Allow-Credentials Access-Control-Allow-Origin, RETAIN_FIRST` in `api-gateway`, and remove `@CrossOrigin(origins = "*")` from `transaction-service` controllers.

### HIGH
4. **`/api/expenses/**` routes to `TRANSACTION-SERVICE` while `expense-service` is unrouted, and `discovery.locator.enabled=true` exposes raw service IDs**
   - **File & Lines:** `backend/api-gateway/src/main/resources/application.properties:14-15,27-30` (cross-ref `api-gateway/README.md:9`, `render.yaml:102-125`)
   - **What:** `/api/expenses/**` is routed to `lb://TRANSACTION-SERVICE`, leaving `expense-service` unrouted despite `render.yaml` deploying it. Meanwhile `discovery.locator.enabled=true` auto-exposes `/<service-id>/**`.
   - **Why:** Route table evolved to point `/api/expenses/**` to `transaction-service` while `discovery.locator.enabled` remained `true`.
   - **Impact:** Split-brain between `expense-service` (which has `/api/expenses/summary` called by frontend `expenseService.js:134`) and `transaction-service` (which lacks `/api/expenses/summary`); arbitrary internal service routes exposed via `/<service-id>/**`.
   - **Fix:** Set `spring.cloud.gateway.discovery.locator.enabled=false` and clarify/align `/api/expenses/**` routing (and ensure `/api/expenses/summary` is served if routed to `transaction-service`).

5. **`JwtAuthenticationFilter` accepts JWTs without an `exp` claim, decodes Base64 key per request, and throws unhandled `500` `DecodingException` on non-Base64 secrets**
   - **File & Lines:** `backend/api-gateway/src/main/java/com/spendwise/gateway/filter/JwtAuthenticationFilter.java:45,97-113,143-149,162-172`
   - **What:** Line 110 allows `claims.getExpiration() == null`; `getSigningKey()` decodes Base64 on every request; `DecodingException` is not caught in `catch (JwtException | IllegalArgumentException)`.
   - **Why:** Missing `@PostConstruct` key initialization and missing null check on `claims.getExpiration()`.
   - **Impact:** Tokens without `exp` never expire; invalid Base64 `JWT_SECRET` causes `500` errors at runtime instead of failing fast on boot.
   - **Fix:** Initialize and validate the HMAC `Key` once in `@PostConstruct` (when configured) and reject tokens with `claims.getExpiration() == null`.

6. **`application-local.properties` hardcodes `server.port=8080` and `localhost:9000` without env placeholders**
   - **File & Lines:** `backend/api-gateway/src/main/resources/application-local.properties:1-3`, `application.properties:2,55`
   - **What:** `local` is the default profile and `application-local.properties` hardcodes `server.port=8080` and `http://localhost:9000/eureka/` without `${PORT:...}` or `${EUREKA_SERVER_URL:...}` fallbacks.
   - **Why:** Env placeholders were omitted from `application-local.properties`.
   - **Impact:** Running without `SPRING_PROFILES_ACTIVE=prod` ignores `PORT` and `EUREKA_SERVER_URL`.
   - **Fix:** Use `${PORT:8080}` and `${EUREKA_SERVER_URL:${EUREKA_CLIENT_SERVICEURL_DEFAULTZONE:http://localhost:9000/eureka/}}`.

### MEDIUM
7. **CORS `allowed-methods` omits `PATCH`, breaking notification read endpoints; `allowed-origins` lacks env placeholder**
   - **File & Lines:** `backend/api-gateway/src/main/resources/application.properties:44-45` (cross-ref `frontend/src/services/notificationService.js:47,51`)
   - **What:** `allowed-methods=GET,POST,PUT,DELETE,OPTIONS` omits `PATCH`.
   - **Why:** `PATCH` was not added when `NotificationController` added `@PatchMapping` for `/read` and `/read-all`.
   - **Impact:** Marking notifications as read from the frontend fails CORS preflight through `api-gateway`.
   - **Fix:** Add `PATCH` to `allowed-methods` (`GET,POST,PUT,DELETE,PATCH,OPTIONS`) and parameterize `allowed-origins` with `${CORS_ALLOWED_ORIGINS:...}`.

8. **Unvalidated `userId` claim format causes downstream `400`, `OPTIONS` doesn't strip forged headers, and `escapeJson` misses backslashes**
   - **File & Lines:** `backend/api-gateway/src/main/java/com/spendwise/gateway/filter/JwtAuthenticationFilter.java:63-65,121,186-189`
   - **What:** `userIdClaim` is not validated as numeric `Long`; `OPTIONS` returns before stripping forged `X-*` headers; `escapeJson` omits `\`.
   - **Why:** Missing claim validation and escaping.
   - **Impact:** Malformed `userId` claims trigger `400` downstream instead of `401` at gateway.
   - **Fix:** Parse/validate positive `Long` for `verifiedUserId` and escape `\` in `escapeJson`.

### LOW
9. **Test gaps & `Dockerfile` improvements**
   - **File & Lines:** `backend/api-gateway/Dockerfile:1,5`, `JwtAuthenticationFilterTest.java:28,53-166`
   - **What:** Lowercase `as builder`, `-DskipTests`, missing `@SpringBootTest` and edge-case tests (`PATCH`, `OPTIONS`, `/api/auth/me`, `/api/auth/users/**`, missing `exp`).
   - **Fix:** Use `AS builder`, `./mvnw`, and expand `JwtAuthenticationFilterTest`.

---

## 4. `auth-service` Findings

### CRITICAL
1. **`JwtService` fails to boot when `JWT_SECRET` env var is unset due to nested Spring placeholder resolution**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/security/JwtService.java:20`
   - **What:** `@Value("${jwt.secret:${JWT_SECRET}}")` fails at startup with `Could not resolve placeholder 'JWT_SECRET' in value "jwt.secret:${JWT_SECRET}"`, even when `jwt.secret` is defined in `application-local.properties`.
   - **Why:** Spring resolves nested `${JWT_SECRET}` inside `@Value` before evaluating `jwt.secret`.
   - **Impact:** **`auth-service` crashes on startup** whenever `JWT_SECRET` is not set as an OS/JVM environment variable (verified in startup run).
   - **Fix:** Change line 20 to `@Value("${jwt.secret:${JWT_SECRET:}}")` (and validate non-blank/Base64/length in `getSignInKey()` / `@PostConstruct`).

2. **Password reset token (`resetUrl`) exposed in public HTTP response and application logs**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/controller/AuthController.java:35,38-40`, `backend/auth-service/src/main/java/com/spendwise/auth/service/PasswordResetService.java:57,102-106,111`
   - **What:** `POST /api/auth/forgot-password` returns `resetUrl` containing the plaintext `rawToken` in the HTTP JSON response and logs it at `INFO` level (observed in `PasswordResetServiceTest` output).
   - **Why:** Debug/convenience return value and logging were left enabled.
   - **Impact:** Unauthenticated account takeover for any user whose email is known.
   - **Fix:** Return `void` from `processForgotPassword`, remove `resetUrl` from the HTTP response in `AuthController`, and remove the `INFO` log printing `resetUrl`.

3. **Hardcoded personal Gmail address & SMTP app password in Java source**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/config/EmailConfig.java:22,25`, `backend/auth-service/src/main/java/com/spendwise/auth/service/AuthEmailServiceImpl.java:31`
   - **What:** Real Gmail username (`tsivaharshavardhanreddy08@gmail.com`) and app password (`dunbtfympyqlkaei`) are hardcoded as `@Value` default fallbacks.
   - **Why:** Live credentials were placed inside `@Value` fallback expressions.
   - **Impact:** Credential exposure in source control; services default to personal Gmail if env vars are omitted.
   - **Fix:** Replace `@Value` defaults with `""` / `no-reply@fintrack.com` (and rotate/revoke the exposed Gmail app password).

4. **Account takeover / IDOR via client-controlled `X-Authenticated-User-Id` header**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/controller/AuthController.java:87-107,115-123`
   - **What:** `resolveUserId` trusts `@RequestHeader("X-Authenticated-User-Id")` ahead of the authenticated JWT `@AuthenticationPrincipal`, and `auth-service` has no `InternalGatewaySecurityFilter`.
   - **Why:** `if (headerUserId != null) return headerUserId;` runs without verifying it matches the JWT `User` principal.
   - **Impact:** Any authenticated user can pass `X-Authenticated-User-Id: <victimId>` on `PUT /api/auth/profile` or `POST /api/auth/change-password` to modify another user's email/account.
   - **Fix:** Resolve `userId` exclusively from the authenticated `User` principal (`if (principal instanceof User u) return u.getId()`), or verify `headerUserId.equals(user.getId())`.

### HIGH
5. **Unauthenticated user enumeration & PII exposure via `/api/auth/users/**` and wide `/actuator/**` permit**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/security/SecurityConfig.java:40-41`, `AuthController.java:82-85`
   - **What:** `GET /api/auth/users/{id}` and all `/actuator/**` endpoints are `.permitAll()` with no `InternalGatewaySecurityFilter`.
   - **Why:** Permitted publicly so `transaction-service` `AuthClient` could call `/api/auth/users/{id}` without a JWT.
   - **Impact:** Sequential user PII dumping (`username`, `email`, `fullName`, `role`, `createdAt`).
   - **Fix:** Restrict `/actuator/**` to `/actuator/health`, `/actuator/info`, and protect `/api/auth/users/**` with an internal gateway/service key check (so only authorized internal services with `X-Internal-Gateway-Key` can call it, while `api-gateway` blocks external access).

6. **Default `local` profile & `application-local.properties` embedded in Docker builds**
   - **File & Lines:** `backend/auth-service/src/main/resources/application.properties:2`, `application-local.properties:1-6`, `Dockerfile:4`
   - **What:** `spring.profiles.default=local` + `COPY src ./src` in `Dockerfile` (no `.dockerignore`) embeds `application-local.properties` with fallback `jwt.secret` and `root` password.
   - **Why:** Local config file on disk without `.dockerignore`.
   - **Impact:** Containers run without `SPRING_PROFILES_ACTIVE=prod` boot using local dev fallback secrets and `localhost:9000`.
   - **Fix:** Add `.dockerignore` excluding `application-local.*`, and use env placeholders in `application-local.properties`.

7. **Case-sensitivity & trimming mismatch in registration, login, and profile updates**
   - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/service/AuthService.java:26-44,63-66,119-125`, `UserRepository.java:11-15`
   - **What:** `register` checks `existsByUsername`/`existsByEmail` before `.trim().toLowerCase()`; `login` uses case-sensitive `findByEmail`; `updateProfile` checks `existsByEmail` case-sensitively.
   - **Why:** Normalization occurs after uniqueness checks.
   - **Impact:** Duplicate mixed-case registration triggers PostgreSQL `DataIntegrityViolationException` (`500`); mixed-case email login fails.
   - **Fix:** Normalize `.trim().toLowerCase()` before DB checks and use `*IgnoreCase` repository methods.

8. **Password policy bypass on `changePassword` & missing validation on `UpdateProfileRequest` / `RegisterRequest`**
   - **File & Lines:** `ChangePasswordRequest.java:12`, `AuthService.java:103-113`, `AuthController.java:102`, `UpdateProfileRequest.java:3-6`, `RegisterRequest.java:13-15,24-25`
   - **What:** `changePassword` only requires `@Size(min = 6)`; `updateProfile` misses `@Valid`; `UpdateProfileRequest` lacks `@Email`/`@Size(max = 100)`; `RegisterRequest.email`/`fullName` lack `@Size(max = 100)`.
   - **Why:** Inconsistent Bean Validation across DTOs.
   - **Impact:** Weak password bypass via `/change-password`; invalid emails or >100-char inputs cause `500` DB errors.
   - **Fix:** Enforce matching `@Pattern` + `@Size` rules and `@Valid` on `updateProfile`.

9. **Account/email enumeration in `login` and `forgot-password`**
   - **File & Lines:** `AuthService.java:64-70`, `PasswordResetService.java:70-74`
   - **What:** `login` returns `404` for unknown users vs `401` for wrong password; `forgot-password` returns `404` for unregistered emails.
   - **Why:** Distinct status codes per failure branch.
   - **Impact:** Attackers can enumerate registered usernames and emails.
   - **Fix:** Return generic `401` `"Invalid username/email or password"` on `login`; consider generic `200 OK` on `forgot-password` (note `PasswordResetServiceTest` currently asserts `404`).

10. **Manual JSON string concatenation & `HttpClient` leak in `AuthEmailServiceImpl`**
    - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/service/AuthEmailServiceImpl.java:148-164,192-201,231-240`
    - **What:** Unescaped `to`, `safeToName`, `fromName`, `fromEmail` in manual JSON strings; new `HttpClient` created per email.
    - **Why:** Manual string building instead of `ObjectMapper` and per-call client instantiation.
    - **Impact:** Quotes in `fullName` break Brevo JSON dispatch; thread/FD leak under load.
    - **Fix:** Use injected `ObjectMapper` and a single `HttpClient` field.

11. **`GlobalExceptionHandler` leaks raw internal exception messages on HTTP 500 & misclassifies 4xx MVC errors**
    - **File & Lines:** `backend/auth-service/src/main/java/com/spendwise/auth/exception/GlobalExceptionHandler.java:40-48`
    - **What:** `@ExceptionHandler(Exception.class)` returns `ex.getMessage()` in HTTP 500 JSON without logging, and catches `HttpMessageNotReadableException` / `MissingServletRequestParameterException` as 500.
    - **Why:** Missing specific handlers and raw `ex.getMessage()` serialization.
    - **Impact:** Leaks SQL/internal details and returns 500 on malformed JSON or missing params.
    - **Fix:** Log `ex`, return a generic message on 500, and add 400/405/409 handlers.

12. **IP rate-limit bypass & DB crash risk via untrusted `X-Forwarded-For` header**
    - **File & Lines:** `AuthController.java:125-132`, `PasswordResetToken.java:38`
    - **What:** `resolveClientIp` trusts raw client-supplied `X-Forwarded-For` without length clamping against `VARCHAR(50)`.
    - **Why:** Manual header split without proxy verification or length limit.
    - **Impact:** Rate-limit bypass on `/forgot-password`; >50 char header causes `500` DB error.
    - **Fix:** Use `server.forward-headers-strategy=framework` + `request.getRemoteAddr()` or validate/truncate to 45 chars.

### MEDIUM
13. **Non-atomic reset token consumption (race condition) & `@Async` triggered before DB commit**
    - **File & Lines:** `PasswordResetService.java:56,109,125-165`, `PasswordResetTokenRepository.java:25-27`
    - **What:** Check-then-save on `consumed` allows concurrent reuse; `@Async` email runs before transaction commit.
    - **Fix:** Use atomic `@Modifying` `UPDATE ... WHERE consumed = false` and `TransactionSynchronizationManager` `afterCommit`.

14. **`JwtService` lazy secret validation, swallowed filter errors, stale JWTs after password reset, & query-param `/validate`**
    - **File & Lines:** `JwtService.java:74-83`, `JwtAuthFilter.java:62-64`, `AuthController.java:109-113`
    - **Fix:** Validate key in `@PostConstruct` (when configured), catch `JwtException` specifically in `JwtAuthFilter`, consider `tokenVersion`, and avoid query-param tokens.

15. **Prod config issues: `ddl-auto=update`, `initialization-fail-timeout=1`, deprecated dialect, missing Eureka fallback**
    - **File & Lines:** `application.properties:10,19,22,24`, `application-prod.properties:4`
    - **Fix:** Tune Hikari `initialization-fail-timeout`, remove redundant `PostgreSQLDialect`, keep `EUREKA_CLIENT_SERVICEURL_DEFAULTZONE` fallback in `prod`, use migrations/`validate` in prod.

16. **`AuthEmailTemplateBuilder` `"Hello null,"` in plain text, hardcoded Gmail `ssl.trust`, & hardcoded Resend sandbox sender**
    - **File & Lines:** `AuthEmailTemplateBuilder.java:101,146`, `EmailConfig.java:59`, `AuthEmailServiceImpl.java:235`
    - **Fix:** Use fallback `"FinTrack User"` in text body, set `ssl.trust` to configured `host`, make Resend sender configurable.

### LOW
17. **Unused DB drivers (`mysql-connector-j`, `h2` in `runtime`), `Dockerfile` hardening, missing indexes/purge on `PasswordResetToken`, unused `AuthenticationManager` bean, and controller/service test gaps**
    - **File & Lines:** `pom.xml:77-86`, `Dockerfile:1,5,7-11`, `PasswordResetToken.java:9-12,38`, `SecurityConfig.java:56-59`, `AuthController.java:120`

---

## 5. `category-service` Findings

### HIGH
1. **`CategoryController.getCategoryById` skips user validation (`validateUser(userId)`)**
   - **File & Lines:** `backend/category-service/src/main/java/com/spendwise/category/controller/CategoryController.java:38-44`
   - **What:** `getCategoryById` does not call `validateUser(userId)` (unlike `getAllCategories`, `createCategory`, `updateCategory`, `deleteCategory`).
   - **Why:** Missing `validateUser(userId)` check in controller method.
   - **Impact:** System categories (`userId == null`) are readable without `X-Authenticated-User-Id` if gateway key is blank, while custom categories fail with `403` when Feign clients omit `X-Authenticated-User-Id`.
   - **Fix:** Add `validateUser(userId)` (or ensure internal Feign clients always pass `X-Authenticated-User-Id`).

2. **`InternalGatewaySecurityFilter` fails open when `INTERNAL_GATEWAY_KEY` is blank & `application.properties` defaults it empty**
   - **File & Lines:** `InternalGatewaySecurityFilter.java:20-21,39-47`, `application.properties:2,12`, `application-local.properties:6`
   - **What:** Blank `internalGatewayKey` disables header checking; `String.equals` is non-constant-time.
   - **Impact:** Direct unauthenticated requests can spoof `X-Authenticated-User-Id` if `INTERNAL_GATEWAY_KEY` is unset.
   - **Fix:** Fail closed in non-local profiles when blank and use `MessageDigest.isEqual`.

3. **Race condition / missing DB unique constraint on normalized category names**
   - **File & Lines:** `Category.java:10-12`, `CategoryService.java:50-67,77-81`
   - **What:** Uniqueness is checked only via `SELECT` before `save()`.
   - **Impact:** Concurrent requests insert duplicate category names.
   - **Fix:** Add unique constraint/index and handle `DataIntegrityViolationException` as `409`.

4. **`ddl-auto=update` in production & incomplete test coverage (`X-User-Id` wrong header in filter tests, no `@WebMvcTest` / `@DataJpaTest`)**
   - **File & Lines:** `application.properties:22`, `InternalGatewaySecurityFilterTest.java:25,43`, `CategoryServiceTest.java`
   - **Fix:** Add `test` H2 config, fix header name to `X-Authenticated-User-Id`, add controller/JPA tests, and use migrations/`validate` in prod.

### MEDIUM
5. **Missing `@RestControllerAdvice` exception handler** (`ResponseStatusException` messages hidden in Spring Boot 3.3).
6. **DTO validation gaps** (`CategoryRequest` lacks `@Size(max=255)` on `description`, `@Size(max=50)` on `icon`, `@Size(max=20)` on `colorCode`, `@Digits(integer=10, fraction=2)` on `budgetLimit`, and exposes unused `userId`).
7. **`CategoryService.getCategories(null)` returns all users' private categories** (`CategoryService.java:27-33`).
8. **`CategoryService.updateCategory` allows blank `icon`/`colorCode`** (`CategoryService.java:85-86`).
9. **Missing `@Index` on `categories.user_id`, missing `@Transactional` boundaries, and un-tuned Hikari pool**.

### LOW
10. **Unused DB drivers (`mysql-connector-j`, `h2` in `runtime`), deprecated `PostgreSQLDialect`, `open-in-view=true`, dead `CategoryApplication.home()` shadowed by filter, `Dockerfile` `as builder`/`-DskipTests`/root user, unused repository methods.**

---

## 6. `expense-service` Findings

### CRITICAL
1. **`CategoryClient` does not forward `X-Internal-Gateway-Key` header**
   - **File & Lines:** `backend/expense-service/src/main/java/com/spendwise/expense/client/CategoryClient.java:10-18`, `ExpenseService.java:137-144,158-168`
   - **What:** No Feign `RequestInterceptor` exists in `expense-service`, so outbound calls to `category-service` omit `X-Internal-Gateway-Key`.
   - **Why:** `FeignClientConfig` (present in `report-service`) was never created in `expense-service`.
   - **Impact:** Whenever `INTERNAL_GATEWAY_KEY` is configured on `category-service`, all category lookups from `expense-service` fail with `403 Forbidden` and fall back to `"Category <id>"`.
   - **Fix:** Add a `FeignClientConfig` `RequestInterceptor` injecting `X-Internal-Gateway-Key` when non-blank.

2. **`CategoryClient` does not forward `X-Authenticated-User-Id` header**
   - **File & Lines:** `backend/expense-service/src/main/java/com/spendwise/expense/client/CategoryClient.java:13-17`, `ExpenseService.java:137-144,158-168`
   - **What:** `getCategoryById(Long id)` and `getAllCategories()` omit `X-Authenticated-User-Id`.
   - **Why:** `@RequestHeader("X-Authenticated-User-Id")` was never added to `CategoryClient`.
   - **Impact:** Every lookup for a user-created custom category fails with `403 Forbidden` in `category-service`; `getAllCategories()` always fails with `401 Unauthorized`.
   - **Fix:** Pass `@RequestHeader("X-Authenticated-User-Id") Long userId` in `CategoryClient` (and pass `userId` from `ExpenseService`).

### HIGH
3. **Base `application.properties` hardcodes `username=root`, `YOUR_PASSWORD`, and production Render Eureka URL**
   - **File & Lines:** `backend/expense-service/src/main/resources/application.properties:10,16-18`
   - **What:** `spring.datasource.username=root`, `spring.datasource.password=${SPRING_DATASOURCE_PASSWORD:YOUR_PASSWORD}`, and `defaultZone` fallback is `https://fintrack-eurekaserver.onrender.com/eureka/`.
   - **Why:** Hardcoded local/dev defaults left in base `application.properties`.
   - **Impact:** Any non-`local`/`prod` profile ignores `SPRING_DATASOURCE_USERNAME` and attempts to connect to production Eureka.
   - **Fix:** Use `${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/fintrack}`, `${SPRING_DATASOURCE_USERNAME:postgres}`, `${SPRING_DATASOURCE_PASSWORD:}`, and `http://localhost:9000/eureka/` fallback in base `application.properties`.

4. **`InternalGatewaySecurityFilter` fails open when `INTERNAL_GATEWAY_KEY` is blank**
   - **File & Lines:** `backend/expense-service/src/main/java/com/spendwise/expense/config/InternalGatewaySecurityFilter.java:20-21,39-47`, `application.properties:2,12`
   - **Fix:** Fail closed in non-local profiles when blank and use `MessageDigest.isEqual`.

5. **`ExpenseController.getExpenses` drops filters when paginated, `getAllExpenses` drops `categoryId`/partial dates, and `PageRequest` lacks bounds validation**
   - **File & Lines:** `ExpenseController.java:36-55`, `ExpenseService.java:44-56`
   - **What:** `page != null` ignores `startDate`, `endDate`, `categoryId`; `page < 0` or `size <= 0` throws `500`; `getAllExpenses` `if/else if` drops `categoryId` when date range is supplied and ignores single-sided dates.
   - **Fix:** Validate `page >= 0`, `1 <= size <= 100`, and support composable filters across both paginated and non-paginated queries.

6. **N+1 Feign calls to `category-service` and no category existence/ownership check on expense writes**
   - **File & Lines:** `ExpenseService.java:39-56,69-107,131-146,156-183`
   - **Fix:** Fetch categories once per list/summary request via `getAllCategories(userId)` into a `Map`, and validate `categoryId` via `categoryClient.getCategoryById(categoryId, userId)` on create/update.

7. **`getSummary` loads all `Expense` entities into memory just to count them; `ddl-auto=update` in prod; minimal test coverage**
   - **File & Lines:** `ExpenseService.java:128-129`, `ExpenseRepository.java:20`, `application.properties:20`, `InternalGatewaySecurityFilterTest.java:1-52`
   - **Fix:** Add `long countByUserId(Long userId)`, fix `X-User-Id` -> `X-Authenticated-User-Id` in filter test, and add controller/service/JPA tests with H2 test config.

### MEDIUM
8. **Missing `@RestControllerAdvice` exception handler** (hides `ResponseStatusException` messages in Spring Boot 3.3).
9. **DTO validation gaps** (`ExpenseRequest` lacks `@Digits(integer=10, fraction=2)` on `amount`, `@Positive` on `categoryId`, `@Size(max=50)` on `paymentMethod`, and exposes unused `userId`).
10. **Service-layer null `userId` bypass on `get/update/delete` (`if (userId != null && ...)`), blank `paymentMethod` saved as `""`, `YearMonth.now()` timezone, and `spendByCategory.put` overwriting colliding category names.**
11. **Missing DB indexes on `(user_id, expense_date)` / `(user_id, category_id)`, missing Hikari `connection-timeout`, missing `@Transactional`, missing Feign timeouts, and `Dockerfile` `EXPOSE 8083` vs prod `8080`.**

### LOW
12. **Unused DB drivers (`mysql-connector-j`, `h2` in `runtime`), deprecated `PostgreSQLDialect`, `open-in-view=true`, dead `ExpenseApplication.home()` shadowed by filter, `Dockerfile` `as builder`/`-DskipTests`/root user, `Object[]` projection.**

---

## 7. `report-service` Findings

### HIGH
1. **`getBudgetAlerts` evaluates all-time spend against monthly budget limits**
   - **File & Lines:** `backend/report-service/src/main/java/com/spendwise/report/service/ReportService.java:182-215` (line `183`)
   - **What:** Calls `getCategoryBreakdown(userId)` (`yearMonth = null`), comparing **all-time** cumulative category spend against monthly `budgetLimit`.
   - **Why:** Current `YearMonth` was not passed to `getCategoryBreakdown`.
   - **Impact:** Once historical multi-month spending exceeds a monthly budget limit, `GET /api/reports/alerts` permanently flags `CRITICAL`/`WARNING` even when current-month spending is ₹0.
   - **Fix:** Pass `YearMonth.now().toString()` on line 183.

2. **`InternalGatewaySecurityFilter` fails open when `INTERNAL_GATEWAY_KEY` is blank, does not trim configured key, and uses non-constant-time comparison**
   - **File & Lines:** `backend/report-service/src/main/java/com/spendwise/report/config/InternalGatewaySecurityFilter.java:20,39-47`, `application.properties:12`
   - **Fix:** Fail closed outside local/test when blank, trim expected key, and use `MessageDigest.isEqual`.

3. **`fetchExpensesForUser` silently swallows Feign/downstream errors and returns HTTP 200 with zeroed metrics**
   - **File & Lines:** `backend/report-service/src/main/java/com/spendwise/report/service/ReportService.java:217-225`
   - **What:** `catch (Exception e)` returns `Collections.emptyList()` on any `transaction-service` error (e.g., `403`, `500`, connection refused).
   - **Impact:** Downstream outages or auth failures silently return `200 OK` with `0` totals instead of surfacing an error.
   - **Fix:** Propagate or translate Feign failures into `502 Bad Gateway` / `503 Service Unavailable`.

4. **`application-local.properties` present in repo despite `.gitignore` and `spring.profiles.default=local`**
   - **File & Lines:** `report-service/src/main/resources/application-local.properties:1-6`, `application.properties:2`
   - **Fix:** Ensure `prod` profile is set in deployments and remove hardcoded/default local secrets from tracked builds.

### MEDIUM
5. **Potential `NullPointerException` when reducing `ExpenseDto.amount`** (`ReportService.java:47-53,70-80,232-234,246-248,305-307` — missing `.filter(Objects::nonNull)`).
6. **`calculateCategoryBreakdown` drops uncategorized expenses (`categoryId == null`), omits `icon`, and only inspects `catExpenses.get(0).getCategory()`** (`ReportService.java:236-280`, `CategoryBreakdownDto.java:9`).
7. **`DashboardReportDto.savingsTrends` and `MonthlyTrendDto.averageTransactionAmount` are never populated (always `null`)** (`ReportService.java:127-147,312-317`).
8. **Unused JPA entities/repositories (`MonthlySummary`, `BudgetAlert`) and returning transient `@Entity` from `ReportController.getBudgetAlerts`** (`ReportService.java:26-33`, `ReportController.java:57`).
9. **No server-side `type` or `startDate`/`endDate` filtering in `ExpenseClient.getAllExpenses`** (`ExpenseClient.java:14-19`, `ReportService.java:217-225`).
10. **Invalid `yearMonth` silently ignored (`catch (Exception ignored)`) and missing `@RestControllerAdvice`** (`ReportService.java:160-169`).
11. **Stale `Dockerfile` (`EXPOSE 8084`) and `README.md` (`8084`, `EXPENSE-SERVICE`, `spendwise_report`)** (`Dockerfile:10`, `README.md:3-6`).

### LOW
12. **Dead `ReportApplication.home()` shadowed by filter** (`ReportApplication.java:23-30`).
13. **`InternalGatewaySecurityFilterTest` uses wrong header `X-User-Id`, weak status assertion (`assertEquals(200)` without checking `chain.getRequest()`), and lacks service/controller tests** (`InternalGatewaySecurityFilterTest.java:25,43,49`).
14. **Unused `pom.xml` dependencies (`spring-boot-starter-validation`, `mysql-connector-j`, `h2` in `runtime`)** (`pom.xml:32-35,57-66`).
15. **Broad `/actuator` prefix bypass instead of `/actuator/health` and `/actuator/info`** (`InternalGatewaySecurityFilter.java:28`).

---

## 8. `transaction-service` Findings

### CRITICAL
1. **Merged properties & hardcoded gateway secret on one line in `application.properties`**
   - **File & Lines:** `backend/transaction-service/src/main/resources/application.properties:12`
   - **What:** Line 12 reads:
     `INTERNAL_GATEWAY_KEY=fintrack-local-secreteureka.instance.instance-id=${spring.application.name}:${server.port}`
   - **Why:** Missing newline between `INTERNAL_GATEWAY_KEY=fintrack-local-secret` and `eureka.instance.instance-id=...`, plus a hardcoded secret in base `application.properties`.
   - **Impact:** `eureka.instance.instance-id` is never set; `INTERNAL_GATEWAY_KEY` resolves to `"fintrack-local-secreteureka.instance.instance-id=transaction-service:8084"`. When the OS env var is unset, `transaction-service` uses that corrupted key while `api-gateway` uses `""`, causing `InternalGatewaySecurityFilter` to reject **all** gateway requests with **`403 Forbidden`**.
   - **Fix:** Replace line 12 with separate clean lines:
     ```properties
     fintrack.internal.gateway-key=${INTERNAL_GATEWAY_KEY:}
     eureka.instance.instance-id=${spring.application.name}:${server.port}
     ```

2. **`CategoryClient` (and `AuthClient`) do not forward `X-Internal-Gateway-Key` or `X-Authenticated-User-Id`**
   - **File & Lines:** `backend/transaction-service/src/main/java/com/spendwise/transaction/client/CategoryClient.java:8-13`, `AuthClient.java:8-13`, `TransactionServiceImpl.java:183-190`, `NotificationServiceImpl.java:244-249,267-273,560-563`
   - **What:** No Feign `RequestInterceptor` exists in `transaction-service`, and `CategoryClient.getCategoryById(Long id)` omits `X-Authenticated-User-Id`.
   - **Why:** Missing `FeignClientConfig` and `@RequestHeader("X-Authenticated-User-Id")` parameter.
   - **Impact:** Calls to `category-service` fail with `403` when `INTERNAL_GATEWAY_KEY` is set or for **any user-created custom category**, returning `category: null` on transactions and silently disabling **all** budget threshold alerts (`NotificationServiceImpl.java:272`). If `auth-service` secures `/api/auth/users/**` with `X-Internal-Gateway-Key`, `AuthClient` also fails without the interceptor.
   - **Fix:** Add a Feign `RequestInterceptor` injecting `X-Internal-Gateway-Key`, and pass `@RequestHeader("X-Authenticated-User-Id") Long userId` in `CategoryClient.getCategoryById`.

3. **Budget threshold check sums ALL categories instead of the expense's `categoryId`**
   - **File & Lines:** `backend/transaction-service/src/main/java/com/spendwise/transaction/service/impl/NotificationServiceImpl.java:287-289`, `TransactionRepository.java:32-37`
   - **What:** `checkCategoryBudgetThresholds` calls `sumAmountByUserIdAndTypeAndDateRange(userId, TransactionType.EXPENSE, start, end)` with no `categoryId` filter.
   - **Why:** Reused total monthly expense query instead of adding a category-scoped sum query.
   - **Impact:** Compares **total spending across all categories** against a single category's budget limit, firing false-positive 80%/100%/exceeded alerts and wrong remaining amounts.
   - **Fix:** Add `sumAmountByUserIdAndTypeAndCategoryIdAndDateRange` to `TransactionRepository` and call it in `NotificationServiceImpl`.

### HIGH
4. **`resolveUser` fabricates a fake `@fintrack.com` email when `AuthClient` fails**
   - **File & Lines:** `backend/transaction-service/src/main/java/com/spendwise/transaction/service/impl/NotificationServiceImpl.java:594-603`
   - **What:** On `AuthClient` failure, returns `"user" + userId + "@fintrack.com"` and proceeds to send emails and save `NotificationDelivery` idempotency keys.
   - **Impact:** Emails go to nonexistent `@fintrack.com` addresses and permanently lock idempotency keys against retries.
   - **Fix:** Return `null` when `AuthClient` fails and skip email dispatch without saving an `idempotencyKey`.

5. **`getTransactions` ignores `categoryId` when `type` or date range is passed, and ignores single-sided dates**
   - **File & Lines:** `backend/transaction-service/src/main/java/com/spendwise/transaction/service/impl/TransactionServiceImpl.java:88-105`
   - **What:** Mutually exclusive `if / else if` branches cause `GET /api/expenses?categoryId=5` (`type=EXPENSE`, `categoryId=5`) to ignore `categoryId`.
   - **Fix:** Use a single composable JPQL query or `Specification<Transaction>` supporting all optional filters simultaneously.

6. **`updateTransaction` silently mutates `type`, `paymentMethod`, and `transactionDate` when omitted**
   - **File & Lines:** `TransactionServiceImpl.java:109-137`, `TransactionRequest.java:23-28,46-61`
   - **What:** DTO defaults (`EXPENSE`, `CARD`, `LocalDate.now()`) overwrite existing `INCOME` / payment method / historical date on `PUT /api/transactions/{id}` when fields are omitted, and `categoryId`/`description` overwrite with `null`.
   - **Fix:** Move creation defaults out of `TransactionRequest` into `createTransaction`, and apply null-safe updates in `updateTransaction`.

7. **`@Async` notification/budget check runs inside uncommitted `@Transactional` `createTransaction`**
   - **File & Lines:** `TransactionServiceImpl.java:25,44-70`, `NotificationServiceImpl.java:204-205,367-368`
   - **What:** Async thread queries PostgreSQL before `createTransaction` commits, missing the newly saved expense in budget threshold sums.
   - **Fix:** Publish an event and handle with `@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)` + `@Async("emailExecutor")`.

8. **N+1 Feign HTTP calls to `category-service` in `getTransactions`**
   - **File & Lines:** `TransactionServiceImpl.java:103-105,183-190`
   - **Fix:** Batch-fetch `categoryClient.getAllCategories(userId)` once per request into a `Map<Long, CategoryDto>`.

9. **`InternalGatewaySecurityFilter` fails open when key is blank & shadows `TransactionApplication.home()`**
   - **File & Lines:** `InternalGatewaySecurityFilter.java:33-47`, `TransactionApplication.java:27-34`
   - **Fix:** Fail closed in non-local profiles when blank, use `MessageDigest.isEqual`, and remove duplicate `"/"` handler.

10. **`@CrossOrigin(origins = "*")` on controllers conflicts with `api-gateway` CORS**
    - **File & Lines:** `TransactionController.java:19`, `NotificationController.java:17`
    - **Fix:** Remove `@CrossOrigin(origins = "*")` from both controllers (CORS is handled by `api-gateway`).

11. **`/api/expenses/{id}` endpoints do not enforce `TransactionType.EXPENSE`**
    - **File & Lines:** `TransactionController.java:136-163`
    - **Fix:** Verify `existing.getType() == TransactionType.EXPENSE` for `/api/expenses/{id}` GET/PUT/DELETE.

12. **`EmailServiceImpl`: SMTP fallback runs when `smtpEnabled=false`, unescaped JSON `to`, and `HttpClient` leak**
    - **File & Lines:** `EmailServiceImpl.java:65-67,89-95,152-155,161`
    - **Fix:** Guard SMTP fallback with `if (!smtpEnabled)`, quote `to` with `quoteJson(to)`, and reuse a single `HttpClient`.

13. **`POST /api/notifications/events/goal` always returns `501 Not Implemented`**
    - **File & Lines:** `NotificationController.java:138-145`
    - **Fix:** Wire to `notificationService.processSavingsGoalEvent(userId, request)` (`202 Accepted`).

### MEDIUM
14. **Delivery idempotency blocks retries on `FAILED`/`DISABLED`, `sendTestEmail` holds `@Transactional` over network I/O, `getOrCreatePreference` race condition, and locale-dependent `String.format("%.2f")` in JSON metadata** (`NotificationServiceImpl.java:157-198,215,335-360,343,380,605-608`, `EmailTemplateBuilder.java:50,114,132,...`).
15. **Missing `@Size`/`@Digits` on `TransactionRequest`, missing `@Valid` on `updatePreferences`, unhandled `DateTimeParseException` in `NotificationController.triggerMonthlySummary`, and no `GlobalExceptionHandler`** (`TransactionRequest.java:14-31`, `NotificationController.java:100-106,151-161`).
16. **Missing `@Index` definitions on `transactions`, duplicate unique constraints on `NotificationDelivery`/`NotificationPreference`** (`Transaction.java:8-10`, `NotificationDelivery.java:9-13,44-45`, `NotificationPreference.java:10-12,19-20`).
17. **`test-email` exposed in prod; `NotificationScheduler` calls `findAll()` and risks `TaskRejectedException` above 510 users** (`NotificationController.java:121-132`, `NotificationScheduler.java:48-59`).
18. **`h2` scoped as `runtime`, missing `mvnw`/`mvnw.cmd` in `transaction-service`, `Dockerfile` `EXPOSE 8084` vs prod `8080`** (`pom.xml:62-66`, `Dockerfile:5,10`).

### LOW
19. **Plain-text `"Hello null,"` in `EmailTemplateBuilder`, non-bulk `clearAllNotifications`, `"WARNING"` vs `"LIMIT_REACHED"` at 100% budget, unused imports, and missing controller/service/scheduler tests** (`EmailTemplateBuilder.java:125,...`, `NotificationServiceImpl.java:138-140,310-314`).

---

## 9. `frontend` & Cross-Service Integration Findings

### CRITICAL
1. **CORS `PATCH` blocked & duplicate CORS headers break notification read actions and transaction API calls**
   - **File & Lines:** `frontend/src/services/notificationService.js:47,51` vs `api-gateway/src/main/resources/application.properties:45` & `TransactionController.java:19` / `NotificationController.java:17`
   - **What:** `markAsRead` and `markAllAsRead` send `PATCH`, which is omitted from `api-gateway`'s `allowed-methods`. `transaction-service` also emits `Access-Control-Allow-Origin: *` alongside the gateway's header.
   - **Fix:** Add `PATCH` to `api-gateway` `allowed-methods`, add `DedupeResponseHeader` in `api-gateway`, and remove `@CrossOrigin` from `transaction-service` controllers.

### HIGH
2. **`expenseService.getSummary()` calls `/api/expenses/summary`, which does not exist in `transaction-service`**
   - **File & Lines:** `frontend/src/services/expenseService.js:134` vs `api-gateway/src/main/resources/application.properties:30` & `TransactionController.java:115-163`
   - **What:** Gateway routes `/api/expenses/**` to `transaction-service`, which has `/api/expenses` CRUD but no `/api/expenses/summary` (only `expense-service` has it). Calls return `404` and silently fall back to `localStorage`.
   - **Fix:** Add `/api/expenses/summary` to `transaction-service` `TransactionController` (returning `totalAmount`, `totalCount`, `currentMonthAmount`, `spendByCategory`) or update routing/client consistently.

3. **Frontend services silently swallow HTTP 401/403/500 errors and fall back to `localStorage` or zeros**
   - **File & Lines:** `frontend/src/services/expenseService.js:34-52,58-61,70-82,91-106,114-129,135-143`, `transactionService.js:16-18,31-33,58-61`, `reportService.js:8,28,36,44`
   - **What:** Broad `catch` blocks treat server/auth errors as offline mode, masking real backend failures and showing stale/empty data.
   - **Fix:** Only fall back on genuine network errors (or surface `401`/`403`/`500` errors clearly and trigger logout/re-auth on `401`).

### MEDIUM
4. **`Navbar` does not sync notification preferences from backend on mount & ignores `savePreferences` promise errors; missing `SUMMARY` filter tab**
   - **File & Lines:** `frontend/src/components/Navbar.jsx:29,50-64,134-138`
   - **What:** `Navbar` initializes preferences only from `localStorage` (`getPreferences()`) without calling `fetchPreferences()`, `handlePrefChange` doesn't await/catch `savePreferences`, and `SUMMARY` notifications have no filter chip.
   - **Fix:** Call `notificationService.fetchPreferences()` on mount and await/handle errors in `handlePrefChange`.

5. **`Login` and `Register` wrappers drop `onNavigateRegister` / `onNavigateLogin` props**
   - **File & Lines:** `frontend/src/pages/Login.jsx:4-5`, `Register.jsx:4-5` vs `App.jsx:117-128`
   - **What:** Props passed from `App.jsx` are ignored when rendering `<Auth />`.
   - **Fix:** Wire or remove unused props cleanly so browser URL/mode stay in sync.

6. **`Goals` page persists only in `localStorage` and never triggers backend goal notifications**
   - **File & Lines:** `frontend/src/pages/Goals.jsx:15-46` vs `NotificationController.java:138-145`
   - **What:** Goals are purely client-side and never call `/api/notifications/events/goal`.
   - **Fix:** Wire `NotificationController.triggerGoalEvent` and optionally emit goal progress events from `Goals.jsx`.

### LOW
7. **Unused `bcryptjs` dependency in `frontend/package.json:12` and unused `alertsCount={1}` prop in `App.jsx:201`**
   - **Fix:** Remove unused `bcryptjs` from `frontend/package.json` and unused `alertsCount` prop from `App.jsx`.
