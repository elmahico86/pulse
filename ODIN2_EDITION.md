# PULSE — AYN Odin 2 Edition (`v1.0.0-odin2`)
## Documentazione Tecnica & Guida alle Modifiche Architetturali

Questo documento descrive in dettaglio l'architettura, le ottimizzazioni hardware e le differenze implementative introdotte in questo fork di **PULSE** (`applicationId = "com.kei.pulse.odin2"`), specificamente ingegnerizzato per l'hardware dell'**AYN Odin 2** (Qualcomm Snapdragon 8 Gen 2 / `SM8550-AB` / `kalama`) nelle varianti Base (8 GB), Pro (12 GB), Max (16 GB) e Portal (120 Hz OLED).

---

## 1. Matrice di Confronto: Upstream vs. Odin 2 Edition

| Caratteristica | Pulse Originale (Upstream) | Pulse: Odin 2 Edition (Questo Fork) |
| :--- | :--- | :--- |
| **Application ID & Versione** | `com.kei.pulse` (`1.19.6`) | **`com.kei.pulse.odin2`** (`1.0.0-odin2`), installabile anche in parallelo. |
| **Dispositivi Target Supportati** | AYN Odin 3 (`CQ8725S`), AYN Thor (`QCS8550`), Retroid Pocket 6. | **AYN Odin 2** (`SM8550` / `SM8550-AB` / `kalama`), AYN Odin 2 Portal + retrocompatibilità Thor/Odin 3. |
| **Target FPS & Anti-Judder** | Array statici (`30, 60, 120` o `60, 90, 120`), 40/45 Hz potenzialmente asincroni. | **Dinamico via WindowManager**: divisori interi esatti del refresh rate ($60\text{ Hz} \rightarrow 30, 60$; $\ge 115\text{ Hz} \rightarrow 30, 40, 60, 120$). |
| **Cadenza Decisionale AutoTDP** | Polling rate a 1000 ms con step alternato (~2000 ms). | **500 ms nominale**: risposte due volte più rapide con costanti di reprobe/decay ricalibrate per 500 ms. |
| **Deadband Framerate** | Deadband fissa / generica. | **Deadband Proporzionale**: $\pm 1.0\text{ FPS}$ per target $\le 30$; $\pm 1.2\text{ FPS}$ per target $50/60\text{ FPS}$. |
| **Anti-Spike & JIT Filter** | Nessun filtro specifico per cali isolati senza saturazione. | **Filtro Anti-Spike**: cali isolati $< 2$ cicli senza bottleneck hardware vengono ignorati (`Action.HOLD`). |
| **Volatile Cap-Detection** | Assente. I carichi a 50 FPS (PAL) o 30 FPS causavano tentativi continui di salita a 60 FPS. | **Riconoscimento Automatico Saturation-Aware**: blocco volatile a 50 FPS o 30 FPS solo in assenza di saturazione GPU/CPU ($\ge 4$ tick a 500 ms) con re-probe periodico (`CAP_REPROBE_TICKS = 60`). |
| **Fast Uncap & Gap Reset** | Assente. | **Sblocco Istantaneo**: ripristino immediato a 60 FPS se il frame rate supera $51.5\text{ FPS}$ (PAL $\rightarrow$ NTSC) o $31.5\text{ FPS}$ (30 $\rightarrow$ 60), oppure dopo gap di rendering prolungati (cambio ROM). |
| **Gestione Core Cortex-X3** | Frequenza massima non limitata (fino a 3.19 GHz). | **Tetto esplicito a 2.016 GHz (`primeCeilingKHz`)**: governato dal toggle *Limit prime core*, visibile a `AutoTuneController` (~63%) e `PowerModel` con lock `chmod 444`. |
| **Controllo GPU Adreno 740** | Nessun tetto intermedio su GPU non satura. | **Clamping a 76% (~520 MHz)** se `gpu_busy < 80%`, con lock `444` su `min_pwrlevel` / `max_pwrlevel`. |
| **Tuning Memoria RAM Dinamico** | Assente. Parametri kernel zRAM/cache invariati. | **Adattivo per Taglio RAM (8 GB vs 12/16 GB)** con snapshot e ripristino esatto dei valori originali del kernel tramite `MemoryTuningCoordinator`. |
| **I/O Sysfs & PServer Binder** | Nuova istanza `RootExec` e processo `sh` a ogni lettura `cat`. | **Fast-path di lettura diretta `File.readText()`** per nodi world-readable + caching del binder `RootExec` con verifica `isBinderAlive` e lock atomico su scrittura script. |
| **Telemetria Potenza HUD** | Stima derivata / teorica. | **Wattaggio Reale Istantaneo**: lettura diretta dal PMIC di batteria ($V \times I$). |

---

## 2. Dettaglio Tecnico dei Moduli Core

### A. Display Target Arbiter (`DisplayController.kt`)
Il display arbiter interroga l'istanza attiva di `WindowManager` per ottenere la frequenza di aggiornamento della modalità video corrente (`defaultDisplay.mode.refreshRate`):
* **Pannelli ad Alto Refresh Rate ($\ge 115\text{ Hz}$, es. Odin 2 Portal a 120 Hz o display esterni)**:
  Espone i target divisori esatti: `[30, 40, 60, 120]`.
* **Pannelli Standard a 60 Hz (Odin 2 Base / Pro / Max)**:
  Espone i target divisori esatti: `[30, 60]`.
* **Prevenzione Frame Judder & Gestione PAL 50 FPS**:
  I selettori non divisori di 60 Hz (40, 45, 50) sono esclusi dai target manuali su pannelli a 60 Hz per evitare cadenze VSync irregolari; i giochi PAL a 50 FPS vengono gestiti automaticamente selezionando il target 60 FPS grazie al rilevamento *Volatile Cap-Lock* di `AutoTuneController`.

### B. Motore AutoTDP con Cap-Detection Volatile (`AutoTuneController.kt`)
Il controller ad anello chiuso opera su finestre di campionamento da 500 ms:
1. **Deadband Proporzionale & Anti-Spike**:
   * Deadband calibrata: $\pm 1.0\text{ FPS}$ per target $\le 30\text{ FPS}$; $\pm 1.2\text{ FPS}$ per target $50\text{ FPS}$ e $60\text{ FPS}$.
   * Cali isolati inferiori a 2 cicli consecutivi in assenza di saturazione hardware (`Bottleneck.NONE`) vengono mantenuti in `Action.HOLD` per assorbire compilazioni runtime di shader o picchi JIT.
2. **Identificazione e Blocco del Cap (Saturation-Aware Engine Cap Lock)**:
   * Con target configurato a 60 FPS, se il frame rate si attesta costantemente tra **49.6 e 50.4 FPS** per almeno 2 secondi ($\ge 4$ cicli a 500 ms) **in assenza di saturazione hardware** (`rawBottleneck == Bottleneck.NONE` e `gpuBusy < 80%`), il sistema aggancia un target effettivo interno di **50 FPS (PAL)**.
   * La stessa identificazione si applica a motori con cap a **30 FPS** ($29.5 - 30.4\text{ FPS}$), evitando falsi positivi quando un gioco scende a 30 FPS per via del VSync double-buffered sotto carico GPU/CPU.
3. **Sblocco Istantaneo (Fast Uncap), Re-probe Periodico e Gap Reset**:
   * Se il frame rate supera **51.5 FPS** o **31.5 FPS**, il blocco viene rimosso immediatamente.
   * Ogni `CAP_REPROBE_TICKS = 60` (~30 s a 500 ms) o dopo una pausa di rendering prolungata (`SESSION_RESET_TICKS`, es. cambio ROM da PAL a NTSC dentro lo stesso emulatore), `clearEngineCap()` riallinea il target a 60 FPS per verificare se il cap è ancora presente.
4. **Isolamento Totale della Persistenza**:
   * Lo stato volatile `engineCapDetected` risiede solo in RAM e viene azzerato ad ogni cambio app tramite `resetSessionState()`.

### C. Mappatura Hardware SM8550 & Gestione Termica (`PerformanceCommandBuilder.kt`)
Lo Snapdragon 8 Gen 2 (`SM8550-AB`) presenta 4 cluster CPU:
* `policy0`: 3x Cortex-A510 (Little, fino a 2.016 GHz)
* `policy3`: 2x Cortex-A710 (Mid-Efficiency, fino a 2.803 GHz)
* `policy5`: 2x Cortex-A715 (Mid-Performance, fino a 2.803 GHz)
* `policy7`: 1x Cortex-X3 (Prime, fino a 3.187 GHz)

#### Prevenzione del Voltage Wall sul Cortex-X3
Sopra i 2.016 GHz, la curva tensione/frequenza del core Cortex-X3 subisce un'impennata esponenziale (*voltage wall*).
* Quando il toggle **Limit prime core** (`primeCoreBoostLimited`) è attivo su Odin 2, `AutoTuneController.primeCeilingKHz` viene impostato a `2_016_000` kHz (~63% del max), impedendo step fantasma oltre il tetto fisico e mantenendo accurato l'apprendimento di `PowerModel`.
* Nel profilo manuale, `PerformanceCommandBuilder` rispetta fedelmente le frequenze del tier/profilo scelto (es. 2.80 GHz su Balanced o 3.19 GHz su Max) applicando il tetto a 2.016 GHz quando `limitPrimeBoost = true`.

#### Controllo GPU Adreno 740
* I nodi `/sys/class/kgsl/kgsl-3d0/min_pwrlevel` e `max_pwrlevel` vengono impostati e bloccati in sola lettura (`chmod 444`).
* In `AutoTuneController`, lo scaling oltre il **76%** (`GPU_UNSATURATED_MAX_PERCENT`, ~520 MHz su Adreno 740) è inibito finché l'impegno effettivo della GPU (`gpu_busy_percentage`) rimane inferiore all'80%.

### D. Tuning Memoria RAM Differenziato (`MemoryTuner.kt` & `MemoryTuningCoordinator.kt`)
All'aggancio di emulatori ad alto consumo di memoria su hardware Odin, `MemoryTuningCoordinator` rileva la RAM fisica da `/proc/meminfo`, salva una snapshot dei valori correnti di `/proc/sys/vm/swappiness` e `/proc/sys/vm/vfs_cache_pressure` e applica profili mirati:

#### 1. Modello 8 GB (Base)
```bash
echo 50 > /proc/sys/vm/vfs_cache_pressure
echo 1 > /proc/sys/vm/compact_memory
```
* **Scopo**: Mantiene `swappiness` al valore stock per evitare overhead CPU di compressione zRAM su SM8550, riduce la pressione di reclaim sulla cache VFS per trattenere shader/texture in page cache e compatta la RAM fisica per i driver Vulkan (Turnip) senza svuotare la page cache attiva.

#### 2. Modelli 12 GB e 16 GB (Pro / Max)
```bash
echo 10 > /proc/sys/vm/swappiness
```
* **Scopo**: Riduce al minimo lo swap su zRAM sfruttando l'ampia disponibilità di RAM fisica.

#### 3. Ripristino Esatto all'Uscita
All'uscita dall'emulatore o alla chiusura del servizio, `restoreMemoryTuning()` ripristina esattamente i valori originali del kernel letti prima della sessione.

#### 4. CPU Floor per Emulatori Complessi
Per emulatori sensibili alla latenza dei thread audio e JIT (NetherSX2, AetherSX2, Winlator), `MemoryTuningCoordinator` imposta un floor minimo della frequenza CPU al 40%, azzerato automaticamente all'uscita dall'emulatore.

---

### E. Telemetria Wattaggio Reale HUD & Ottimizzazione I/O (`OverlayStats.kt`, `RootSupport.kt`, `SystemTuning.kt`)
* **Wattaggio Reale Istantaneo**:
  $$\text{Wattaggio Reale} = \frac{|\text{current\_now}|}{1\,000\,000} \times \frac{\text{voltage\_now}}{1\,000\,000}$$
* **Zero-IPC Direct Read & Binder Caching**:
  * `SystemTuning.cat` e `PServerSysfsReader` tentano prima la lettura diretta in-process (`File(path).readText()`) e ricorrono a `PServer` solo come fallback SELinux.
  * `RootSupport` mantiene in cache l'istanza `RootExec` verificando `binder.isBinderAlive`, eliminando la riflessione ripetuta su `ServiceManager` ad ogni tick, e serializza in modo atomico scrittura ed esecuzione degli script sotto `pServerLock`.
  * I log diagnostici (`AUTO_DEBUG`, `DEBUG_LOG`) sono vincolati a `BuildConfig.DEBUG`, azzerando l'I/O diagnostico nelle build Release.

---

## 3. Suite di Test e Validazione Continua

Il progetto include **417 test unitari automatici (100% passati)** con suite dedicate:
* `AutoTuneCapDetectionTest`: verifica del lock a 50 e 30 FPS, guardia contro saturazione GPU in VSync double-buffered, sblocco fast-uncap, reset su render gap prolungato, re-probe periodico, tetto `primeCeilingKHz` e isolamento persistenza.
* `DisplayControllerTest`: verifica dei divisori esatti `[30, 60]` su 60 Hz e `[30, 40, 60, 120]` su display $\ge 115\text{ Hz}$.
* `MemoryTunerTest`: verifica del parsing `/proc/meminfo`, classificazione 8 GB vs 12/16 GB, `compact_memory`, snapshot/restore dei valori kernel originali e segment matching anti-falsi positivi.
* `GameplaySessionTrackerTest`: verifica del tracciamento tempo di gioco, pause, riprese e cambi applicazione.
* `PerformanceCommandBuilderOdin2Test`: verifica del tetto opzionale a 2.016 GHz su `policy7`, rispetto dei profili manuali (es. 2.80 GHz Balanced), risoluzione autorevole di `socModelProvider` e lock `444` dei power level GPU.
* `MegabonkThorFixtureTest` & `MegabonkOdin3FixtureTest`: regression test su tracce logcat reali registrate su hardware fisico.

---

## 4. Compilazione, Installazione e Verifica Integrità

### Build da Terminale
```bash
# Esecuzione completa dei test unitari e lint
./gradlew testDebugUnitTest lintDebug

# Compilazione APK Debug e Release
./gradlew assembleDebug assembleRelease
```

### Verifica Integrità e Firma GPG
```bash
# Verifica del checksum SHA-256
sha256sum -c SHA256SUMS

# Verifica della firma crittografica GPG
gpg --verify SHA256SUMS.asc SHA256SUMS
```

---

## 5. Licenza e Attribuzioni

Questo software è distribuito sotto licenza **GNU General Public License v2.0 (GPL-2.0)**.
Basato sul progetto originale [PULSE](https://github.com/keiretrogaming/pulse) di Kei Retro Gaming, che ringraziamo per l'eccellente architettura no-root di partenza.
Tutti i diritti, marchi e attribuzioni di terze parti sono preservati in conformità a [NOTICE.md](NOTICE.md) e [LICENSE](LICENSE).
