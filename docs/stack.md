# Librerías decididas, sin código todavía

Referencia única — no duplicar estas decisiones en otro `.md`. Se implementan cuando arranque la
feature que las necesita, no antes.

- **Navegación**: Navigation 3 (`org.jetbrains.androidx.navigation3`) — oficial, estable en KMP desde
  Compose Multiplatform 1.10, sin dependencia de terceros.
- **Auth Google**: Android → Credential Manager + `googleid` + `play-services-auth`
  (`AuthorizationClient` para los scopes de Drive). iOS → Google Sign-In SDK vía **SPM** (plugin
  `spm4Kmp`, genera un XCFramework) — CocoaPods (`kotlin("native.cocoapods")`) como fallback si la
  integración por SPM da fricción.
- **Google Drive**: sin SDK — no existe uno KMP y los de Google son Android-only. REST directo vía Ktor
  + bearer token, que de todas formas es lo que ya asume el motor de sync (shard read-modify-write).
- **Dinero**: sin librería. `Money(minorUnits: Long, moneda: Moneda)` — unidades mínimas enteras, con
  `Moneda.scale` (0 para CLP, 2 para el resto) resolviendo el punto decimal. Es el estándar de la
  industria para almacenar y transportar montos (el `amount` de Stripe es exactamente esto) y deja la
  columna en `INTEGER`, así que los totales por categoría se hacen con `SUM()` en SQL en vez de traer
  cada fila a Kotlin. Nunca `Double`. Multiplicación y división (split de un gasto, conversión FX,
  porcentajes) requieren redondeo explícito — es deliberado: el redondeo de plata es una decisión del
  dominio, no un default de librería.
  Se descartó `com.ionspin.kotlin:bignum`, la única opción KMP para `BigDecimal` en `commonMain`: su
  único release publicado (0.3.10, julio 2024) arrastra un bug de redondeo en `divide` que el autor
  arregló en `main` en junio 2025 y nunca liberó.
- **Logging**: Kermit (`co.touchlab:kermit`) por sobre Napier — más mantenido, con writers nativos por
  plataforma (Logcat/os_log) y hooks de Crashlytics ya resueltos.
- **Íconos**: `com.composables:icons-lucide-cmp` — Lucide empaquetado 1:1 para Compose Multiplatform, no
  hace falta bundlear los SVG a mano.
- **Componentes headless**: módulos 2.x de Compose Unstyled (mismo maker que `icons-lucide-cmp`),
  agregados por componente — por ejemplo `com.composables:composeunstyled-dialog` — primitivas sin
  estilo (`ModalBottomSheet`, `Dialog`, `Popup`, `DropdownMenu`) para skinear con diseño propio, el
  equivalente de Radix (que ya usan en la web) para Compose Multiplatform. Da la plomería de
  accesibilidad/foco/estado y el cableado del gesto de drag — **no trae animaciones ni feeling nativo**,
  eso se diseña encima con las APIs de animación de Compose, igual que ya hacían con el `BottomSheet`
  bespoke de la web. La arquitectura y las reglas de uso viven únicamente en `docs/ui/architecture.md`.
- **Gráficos**: Vico (`com.patrykandpatrick.vico:compose`) **fijado en 3.2.3**, porque el AAR de
  Android de la 3.3.0 declara `minCompileSdk=37` y el proyecto compila con 36. Antes de subir de
  versión, revisar el `minCompileSdk` del AAR. Publica `iosArm64` e `iosSimulatorArm64` y exige
  `kotlinx-coroutines` 1.11.0. Se usa solo para los gráficos cartesianos (`CartesianChart` con
  `ColumnCartesianLayer` y `LineCartesianLayer`: evolución, ritmo y meses de una categoría), pintado
  con los tokens. La dona y las barras de distribución son Compose propio: la dona de Vico es
  experimental y esas formas no tienen ejes. Componentes en `docs/ui/components.md`.
- **Imágenes / preferencias / listas paginadas**: Coil 3, DataStore, Paging 3 — ya cubiertos por skills
  instaladas (`android-skills:coil-compose`, `android-skills:datastore`, `android-skills:paging`), sin
  nada que decidir.
- **Manrope (fuente) y `BottomSheet`/`Toast`/`PagedGrid`** (componentes bespoke del diseño de moneta):
  no son una librería a elegir — se construyen con primitivas de Compose (`Font`/`FontResource`,
  `Modifier`/`AnimatedContent`), igual que en la versión web.
- **Tokens visuales**: la paleta, tipografía, radios y medidas observadas en Moneta se portan a tokens
  propios de Tallybook. Todo valor visual estático, incluido spacing y tamaños de texto, debe provenir
  del sistema de tokens definido en `docs/ui/architecture.md`. Material puede seguir presente mientras
  dure la migración, pero no define el tema ni los componentes finales.
- **Reporte de errores**: Sentry Kotlin Multiplatform 0.30.0 (sobre sentry-android 8.64.0), solo en
  `androidMain` por ahora; iOS usa un sink vacío hasta la pasada end-to-end (backlog). Es el SDK KMP
  oficial sobre los SDK nativos y el más probado para crashes; PostHog, Crashlytics, Datadog y
  OpenTelemetry no cubrían crashes KMP o necesitaban servidor propio. Evidencia:
  [releases](https://github.com/getsentry/sentry-kotlin-multiplatform/releases),
  [docs KMP](https://docs.sentry.io/platforms/kotlin/guides/kotlin-multiplatform/); integración en
  [Error reporting](features/error-reporting.md).
