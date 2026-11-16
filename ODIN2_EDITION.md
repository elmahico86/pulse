# PULSE — AYN Odin 2 Edition (`v1.0.0-odin2`)
## Documentazione Tecnica & Guida alle Modifiche Architetturali

Questo documento descrive in dettaglio l'architettura, le ottimizzazioni hardware e le differenze implementative introdotte in questo fork di **PULSE** (`applicationId = "com.kei.pulse.odin2"`), specificamente ingegnerizzato per l'hardware dell'**AYN Odin 2** (Qualcomm Snapdragon 8 Gen 2 / `SM8550-AB` / `kalama`) nelle varianti Base (8 GB), Pro (12 GB), Max (16 GB) e Portal (120 Hz OLED), preservando intatto il comportamento upstream su AYN Odin 3 (`CQ8725S`), AYN Thor e Retroid Pocket 6 (`QCS8550`).

---

## 1. Matrice di Confronto: Upstream vs. Odin 2 Edition

| Caratteristica | Pulse Originale (Upstream) | Pulse: Odin 2 Edition (Questo Fork) |
| :--- | :--- | :--- |
| **Application ID & Versione** | `com.kei.pulse` (`1.19.6`) | **`com.kei.pulse.odin2`** (`1.0.0-odin2`), installabile anche in parallelo. |
| **Dispositivi & Isolamento Tuning** | AYN Odin 3 (`CQ8725S`), AYN Thor (`QCS8550`), Retroid Pocket 6. | **AYN Odin 2** (`SM8550` / `SM8550-AB` / `kalama`) + Portal (120 Hz). Flag `appliesOdin2Tuning` dedicato affinché Odin 3 e Thor/RP6 mantengano il comportamento nativo upstream. |
| **Target FPS Unificati** | Liste statiche per SoC. | **Fonte unica `PerAppConfig.fpsTargetsFor(soc, panelMaxHz)`** basata su `supportedModes.maxOf { it.refreshRate }`: Odin 2 60 Hz $\rightarrow [30, 60]$; Odin 2 Portal 120 Hz $\rightarrow [30, 40, 60, 120]$; Odin 3 $\rightarrow [30, 60, 120]$; Thor/RP6 $\rightarrow [60, 90, 120]$. |
| **Cadenza Decisionale AutoTDP** | Polling rate a 1000 ms con step alternato (~2000 ms). | **500 ms nominale**: risposte due volte più rapide con costanti di reprobe/decay ricalibrate per 500 ms. |
| **Deadband & Anti-Spike Filter** | Deadband fissa / generica. | **Deadband Proporzionale** ($\pm 1.0\text{ FPS}$ per $\le 30$; $\pm 1.2\text{ FPS}$ per $50/60$) + filtro **Anti-Spike** ($< 2$ cicli senza saturazione). |
| **Volatile Cap-Detection** | Assente. | **Frame-Budget Plausibility Lock**: blocco volatile a 30 FPS (`gpuBusy < 45%`, `coreBusy < 45%`) o 50 FPS PAL (`< 75%`) con **backoff esponenziale del re-probe** ($30\text{ s} \rightarrow 60\text{ s} \rightarrow 120\text{ s} \rightarrow 300\text{ s}$). |
| **Fast Uncap & Gap Reset** | Assente. | **Sblocco Istantaneo** se $> 51.5\text{ FPS}$ / $> 31.5\text{ FPS}$, oppure su render gap prolungati (`clearEngineCap(reachedTarget = false)`). |
| **Semantica Unificata Prime Boost Limit** | Toglie solo il top turbo bin in modalità manuale. | **`DeviceProfile.primeBoostLimitFreqKHz`**: su Odin 2 applica il tetto Cortex-X3 a **2.016 GHz** sia in Manuale (`TunerViewModel`) sia in AutoTDP (`primeCeilingKHz`); su Odin 3 / Thor / RP6 rimuove solo il turbo bin superiore. |
| **Controllo GPU Adreno 740** | Nessun tetto intermedio su GPU non satura. | **Clamping a 76% (~520 MHz)** se `gpu_busy < 80%` (attivo solo con `odin2GpuClampEnabled`), con lock `444` su `min_pwrlevel` / `max_pwrlevel`. |
| **Tuning Memoria RAM & Crash Recovery** | Assente. | **Adattivo per Taglio RAM (8 GB vs 12/16 GB)** su Odin 2 con snapshot persistito in DataStore (`saved_vm_swappiness`, `saved_vm_vfs_pressure`) e ripristino automatico anche dopo crash/force-stop. |
| **I/O Sysfs & PServer Binder** | Nuova istanza `RootExec` e processo `sh` a ogni lettura `cat`. | **Fast-path di lettura diretta `File.readText()`** + caching del binder `RootExec` con verifica `isBinderAlive` e lock atomico rientrante su scrittura ed esecuzione script. |
| **Telemetria Potenza HUD** | Stima derivata / teorica. | **Wattaggio Reale Istantaneo**: lettura diretta dal PMIC di batteria ($V \times I$). |

---

## 2. Dettaglio Tecnico dei Moduli Core

### A. Fonte Unica dei Target FPS (`PerAppConfig.fpsTargetsFor` & `DisplayController.kt`)
`DisplayController.readRefreshRate` interroga `display.supportedModes.maxOfOrNull { it.refreshRate }`, rilevando il refresh rate **massimo fisico** del pannello (indipendentemente da eventuali cap `peak_refresh_rate` applicati a runtime da PULSE).
La funzione `PerAppConfig.fpsTargetsFor(soc, panelMaxHz)` è l'unica fonte condivisa da `TunerViewModel`, `QuickAccessPanel` e `AutoTdpSessionCoordinator`:
* **AYN Odin 2 Base / Pro / Max (60 Hz)**: `[30, 60]` (i titoli PAL a 50 FPS sono gestiti automaticamente dal cap-lock sotto target 60 FPS).
* **AYN Odin 2 Portal ($\ge 115\text{ Hz}$)**: `[30, 40, 60, 120]`.
* **AYN Odin 3 (`CQ8725S`)**: `[30, 60, 120]`.
* **AYN Thor / Retroid Pocket 6 (`QCS8550`)**: `[60, 90, 120]`.

### B. Motore AutoTDP con Frame-Budget Cap-Detection (`AutoTuneController.kt`)
Il controller ad anello chiuso opera su finestre di campionamento da 500 ms:
1. **Deadband Proporzionale & Anti-Spike**:
   * Deadband calibrata: $\pm 1.0\text{ FPS}$ per target $\le 30\text{ FPS}$; $\pm 1.2\text{ FPS}$ per target $50\text{ FPS}$ e $60\text{ FPS}$.
   * Cali isolati inferiori a 2 cicli consecutivi in assenza di saturazione hardware (`Bottleneck.NONE`) vengono mantenuti in `Action.HOLD`.
2. **Soglie di Plausibilità dal Budget per Frame (VSync Guard)**:
   * Un frame a 60 FPS richiede $\le 16.7\text{ ms}$. In un calo a 30 FPS causato da VSync double-buffered (frame da $33.3\text{ ms}$), una GPU occupata al 60% sta impiegando $\sim 20\text{ ms}$ a frame e non può fisicamente raggiungere 60 FPS.
   * Il controller blocca il cap a **30 FPS** solo se `rawBottleneck == Bottleneck.NONE && gpuBusy < 45% && coreBusy < 45%`, e a **50 FPS (PAL)** solo se `gpuBusy < 75% && coreBusy < 75%`.
3. **Backoff Esponenziale del Re-probe & Reset su Render Gap**:
   * Per evitare oscillazioni inutili ogni 30 s durante sessioni PAL prolungate, l'intervallo di re-probe raddoppia a ogni conferma sullo stesso contenuto: $30\text{ s} \rightarrow 60\text{ s} \rightarrow 120\text{ s} \rightarrow \text{max } 300\text{ s}$ (`CAP_REPROBE_MAX_TICKS = 600`).
   * Sblocco immediato (*Fast Uncap*) se il frame rate supera **51.5 FPS** o **31.5 FPS**, oppure dopo un render gap prolungato (`clearEngineCap(reachedTarget = false, resetBackoff = true)`), garantendo risposta immediata dopo i caricamenti.

### C. Gestione Unificata Cortex-X3 e Adreno 740 (`DeviceProfiles.kt`, `AutoTuneController.kt`)
Lo Snapdragon 8 Gen 2 (`SM8550-AB`) dell'Odin 2 presenta 4 cluster CPU (`policy0` 3x A510, `policy3` 2x A710, `policy5` 2x A715, `policy7` 1x Cortex-X3 fino a 3.187 GHz):
* **Semantica Unificata di *Limit prime core* (`DeviceProfile.primeBoostLimitFreqKHz`)**:
  * Su **AYN Odin 2** (`primeEfficiencyCeilingKHz = 2_016_000`), attivare *Limit prime core* imposta il tetto del Cortex-X3 a **2.016 GHz** (~63% del max) **sia** nel profilo manuale Custom (`TunerViewModel`) **sia** in AutoTDP (`autoTune.primeCeilingKHz`), evitando che `AutoTuneController` o `PowerModel` eseguano step fantasma sopra il tetto.
  * Su **AYN Odin 3, Thor e RP6** (`primeEfficiencyCeilingKHz = null`), lo stesso toggle mantiene la semantica *no-turbo* (penultimo OPP disponibile) sia in Manuale sia in AutoTDP.
* **Isolamento `appliesOdin2Tuning` per GPU Adreno 740**:
  * Il tetto del **76%** (`GPU_UNSATURATED_MAX_PERCENT`, ~520 MHz su Adreno 740) quando `gpu_busy < 80%` è governato da `odin2GpuClampEnabled = AutoTuneController.appliesOdin2Tuning(soc)` (attivo esclusivamente su Odin 2).

### D. Tuning Memoria RAM con Crash-Recovery (`MemoryTuner.kt` & `MemoryTuningCoordinator.kt`)
Attivo esclusivamente su hardware Odin 2 (`appliesOdin2Tuning`), `MemoryTuningCoordinator` rileva la RAM fisica da `/proc/meminfo`, salva in `SettingsStorage` (`DataStore`) i valori originali di `/proc/sys/vm/swappiness` e `/proc/sys/vm/vfs_cache_pressure` e applica profili mirati:
* **Modello 8 GB (Base)**: `echo 50 > /proc/sys/vm/vfs_cache_pressure; echo 1 > /proc/sys/vm/compact_memory` (compatta le pagine per Turnip/Vulkan senza svuotare la page cache attiva e senza alzare `swappiness`).
* **Modelli 12 GB e 16 GB (Pro / Max)**: `echo 10 > /proc/sys/vm/swappiness`.
* **Ripristino Esatto & Crash Recovery**: all'uscita dall'emulatore (o al successivo avvio del servizio tramite `recoverIfNeeded()` se il processo viene terminato da OOM/force-stop), i parametri vengono ripristinati ai valori originali del kernel.

---

## 3. Architettura Modulare del Servizio e Suite di Test

`ForegroundAppMonitorService` delega le responsabilità di dominio a coordinator dedicati e testati:
* `AutoTdpSessionCoordinator`: ciclo di vita sessione AutoTDP, regolazione target/bias/primeCeiling, step a 500 ms e re-assert contro il demone OEM.
* `FanSessionCoordinator`: gestione curva ventola custom PI/spline, auto-calibrazione e loop a 120 ms.
* `MemoryTuningCoordinator`: tuning VM `/proc/sys/vm/*` con persistenza crash-safe e CPU floor al 40% per emulatori complessi.
* `RgbCoordinator`: controllo LED joystick (Battery, Heat, Manual) e spegnimento a schermo spento.
* `BrightnessVolumeController` & `GameplaySessionTracker`.

Il progetto include **424 test unitari automatici (100% passati)**, zero errori Lint (`lintDebug`) e pipeline CI con supporto per firma APK Release (`ANDROID_KEYSTORE_BASE64`) e firma crittografica GPG (`SHA256SUMS.asc`).

---

## 4. Licenza e Attribuzioni

Questo software è distribuito sotto licenza **GNU General Public License v2.0 (GPL-2.0)**.
Basato sul progetto originale [PULSE](https://github.com/keiretrogaming/pulse) di Kei Retro Gaming, che ringraziamo per l'eccellente architettura no-root di partenza.
Tutti i diritti, marchi e attribuzioni di terze parti sono preservati in conformità a [NOTICE.md](NOTICE.md) e [LICENSE](LICENSE).
