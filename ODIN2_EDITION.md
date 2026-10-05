# PULSE — AYN Odin 2 Edition (v1.0)
## Documentazione Tecnica & Guida alle Modifiche Architetturali

Questo documento descrive in dettaglio l'architettura, le ottimizzazioni hardware e le differenze implementative introdotte in questo fork di **PULSE**, specificamente ingegnerizzato per l'hardware dell'**AYN Odin 2** (Qualcomm Snapdragon 8 Gen 2 / `SM8550-AB` / `kalama`) nelle varianti Base (8 GB), Pro (12 GB), Max (16 GB) e Portal (120 Hz OLED).

---

## 1. Matrice di Confronto: Upstream vs. Odin 2 Edition

| Caratteristica | Pulse Originale (Upstream) | Pulse: Odin 2 Edition (Questo Fork) |
| :--- | :--- | :--- |
| **Dispositivi Target Supportati** | AYN Odin 3 (`CQ8725S`), AYN Thor (`QCS8550`), Retroid Pocket 6. | **AYN Odin 2** (`SM8550` / `SM8550-AB` / `kalama`), AYN Odin 2 Portal + retrocompatibilità Thor/Odin 3. |
| **Target FPS & Anti-Judder** | Array statici (`30, 60, 120` o `60, 90, 120`), 40/45 Hz potenzialmente asincroni. | **Dinamico via WindowManager**: divisori esatti del refresh rate attivo ($60\text{ Hz} \rightarrow 30, 50, 60$; $\ge 115\text{ Hz} \rightarrow 30, 40, 60, 120$). |
| **Cadenza Decisionale AutoTDP** | Polling rate a 1000 ms con step alternato (~2000 ms). | **500 ms nominale**: risposte due volte più rapide e finestre di campionamento calibrate. |
| **Deadband Framerate** | Deadband fissa / generica. | **Deadband Proporzionale**: $\pm 1.0\text{ FPS}$ per target $\le 30$; $\pm 1.2\text{ FPS}$ per target $50/60\text{ FPS}$. |
| **Anti-Spike & JIT Filter** | Nessun filtro specifico per cali isolati senza saturazione. | **Filtro Anti-Spike**: cali isolati $< 2$ cicli senza bottleneck hardware vengono ignorati (`Action.HOLD`). |
| **Volatile Cap-Detection** | Assente. I carichi a 50 FPS (PAL) o 30 FPS causavano tentativi continui di salita a 60 FPS. | **Riconoscimento Automatico**: blocco volatile a 50 FPS o 30 FPS se il frame rate è stabile per $> 2\text{ s}$ ($\ge 4$ tick a 500 ms). |
| **Fast Uncap (PAL $\rightarrow$ NTSC)** | Assente. | **Sblocco Istantaneo**: ripristino immediato a 60 FPS se il frame rate supera $51.5\text{ FPS}$ (PAL $\rightarrow$ NTSC) o $31.5\text{ FPS}$ (30 $\rightarrow$ 60). |
| **Isolamento Persistenza** | N/A | Lo stato `engineCapDetected` risiede esclusivamente in RAM volatile e viene resettato ad ogni cambio app (`resetSessionState()`). |
| **Gestione Core Cortex-X3** | Frequenza massima non limitata (fino a 3.19 GHz). | **Tetto a 2.016 GHz con lock `chmod 444`**: previene il *voltage wall* e il surriscaldamento del Prime core. |
| **Disaccoppiamento Adreno 740** | `adrenoboost` dipendente dal governor CPU stock. | **`adrenoboost = 0`**: scaling GPU disaccoppiato da CPU; tetto a 520 MHz se `gpu_busy < 80%`. |
| **Tuning Memoria RAM Dinamico** | Assente. Parametri kernel zRAM/cache invariati. | **Adattivo per Taglio RAM (8 GB vs 12/16 GB)**: ottimizzazione di `swappiness`, `vfs_cache_pressure` e `drop_caches`. |
| **CPU Floor Emulatori Complessi** | Nessun floor dedicato per NetherSX2 o Winlator. | **Floor CPU al 40%** per prevenire micro-stutter di avvio thread su NetherSX2, AetherSX2 e Winlator. |
| **Telemetria Potenza HUD** | Stima derivata / teorica. | **Wattaggio Reale Istantaneo**: lettura diretta dal PMIC di batteria ($V \times I$). |

---

## 2. Dettaglio Tecnico dei Moduli Core

### A. Display Target Arbiter (`DisplayController.kt`)
Il display arbiter interroga l'istanza attiva di `WindowManager` per ottenere la frequenza di aggiornamento della modalità video corrente (`defaultDisplay.mode.refreshRate`):
* **Pannelli ad Alto Refresh Rate ($\ge 115\text{ Hz}$, es. Odin 2 Portal a 120 Hz o display esterni)**:
  Espone i target: `[30, 40, 60, 120]`.
* **Pannelli Standard a 60 Hz (Odin 2 Base / Pro / Max)**:
  Espone i target: `[30, 50, 60]`.
* **Prevenzione Frame Judder**:
  I selettori a 40 FPS e 45 FPS vengono rigorosamente esclusi su display a 60 Hz poiché non essendo sottomultipli interi causerebbero frame pacing irregolare e stutter visivo.

### B. Motore AutoTDP con Cap-Detection Volatile (`AutoTuneController.kt`)
Il controller ad anello chiuso opera su finestre di campionamento da 500 ms con logica a tre stati:
1. **Deadband Proporzionale & Anti-Spike**:
   * Deadband calibrata: $\pm 1.0\text{ FPS}$ per target $\le 30\text{ FPS}$; $\pm 1.2\text{ FPS}$ per target $50\text{ FPS}$ e $60\text{ FPS}$.
   * Cali isolati inferiori a 2 cicli consecutivi in assenza di saturazione hardware (`Bottleneck.NONE`) vengono mantenuti in `Action.HOLD` per assorbire compilazioni runtime di shader o picchi JIT del motore grafico.
2. **Identificazione e Blocco del Cap (Engine Cap Lock)**:
   * Con target configurato a 60 FPS, se il frame rate si attesta costantemente tra **49.6 e 50.4 FPS** per almeno 2 secondi ($\ge 4$ cicli a 500 ms) dopo un tentativo di incremento clock o con clock al massimo, il sistema aggancia un target effettivo interno di **50 FPS (PAL)**.
   * La stessa identificazione si applica a motori con cap a **30 FPS** ($29.5 - 30.4\text{ FPS}$).
   * Appena bloccato il cap, AutoTDP smette di sprecare energia cercando di raggiungere 60 FPS e inizia l'harvesting (`Action.TRIM`) delle frequenze superflue, riducendo l'assorbimento da ~14 W a 6–8 W.
3. **Trigger di Sblocco Istantaneo (Fast Uncap)**:
   * Nel momento in cui il frame rate supera **51.5 FPS** (es. passaggio da sequenza di gioco PAL a menu NTSC o caricamento superato) o **31.5 FPS** (da 30 a 60 FPS), il blocco viene rimosso immediatamente e il target torna al valore configurato (60 FPS).
4. **Isolamento Totale della Persistenza**:
   * Lo stato volatile `engineCapDetected` non viene mai salvato nelle preferenze persistenti (`PerAppConfigStorage`), prevenendo la corruzione delle configurazioni utente.
   * Il reset completo viene garantito dal metodo `resetSessionState()`, invocato ad ogni cambio di applicazione da `ForegroundAppMonitorService`.

### C. Mappatura Hardware SM8550 & Gestione Termica (`PerformanceCommandBuilder.kt`)
Lo Snapdragon 8 Gen 2 (SM8550-AB) presenta 4 cluster CPU:
* `policy0`: 3x Cortex-A510 (Little, fino a 2.016 GHz)
* `policy3`: 2x Cortex-A710 (Mid-Efficiency, fino a 2.803 GHz)
* `policy5`: 2x Cortex-A715 (Mid-Performance, fino a 2.803 GHz)
* `policy7`: 1x Cortex-X3 (Prime, fino a 3.187 GHz)

#### Prevenzione del Voltage Wall sul Cortex-X3
Sopra i 2.016 GHz, la curva tensione/frequenza del core Cortex-X3 subisce un'impennata esponenziale (*voltage wall*), generando un calore sproporzionato a fronte di minimi incrementi prestazionali. Il builder applica un tetto rigido su `policy7`:
```bash
echo 2016000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq
chmod 444 /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq
```
Il blocco in sola lettura (`chmod 444`) impedisce al demone termico OEM (`perfd` / `perf-hal`) di forzare il core a 3.19 GHz.

#### Disaccoppiamento e Controllo GPU Adreno 740
* **Disattivazione Adrenoboost**:
  ```bash
  if [ -f /sys/class/kgsl/kgsl-3d0/devfreq/adrenoboost ]; then
      echo 0 > /sys/class/kgsl/kgsl-3d0/devfreq/adrenoboost
  fi
  ```
  Impedisce al driver GPU di sparare frequenze massime in risposta a picchi di carico della sola CPU.
* **Clamping GPU a 520 MHz**:
  In `AutoTuneController`, lo scaling verso le frequenze massime ($> 520\text{ MHz}$, fino a 680+ MHz) è inibito finché l'impegno effettivo della GPU (`gpu_busy_percentage`) rimane inferiore all'80%.

### D. Tuning Memoria RAM Differenziato (`MemoryTuner.kt`)
All'aggancio di emulatori complessi o ad alto consumo di memoria (Winlator, Mobox, Eden, Yuzu, Suyu, Sudachi, Citra, Dolphin, NetherSX2, AetherSX2), il servizio rileva la RAM fisica da `/proc/meminfo` ed applica profili kernel mirati:

#### 1. Modello 8 GB (Base)
```bash
echo 80 > /proc/sys/vm/swappiness
echo 50 > /proc/sys/vm/vfs_cache_pressure
sync
echo 3 > /proc/sys/vm/drop_caches
```
* **Scopo**: Previene lo swap thrashing, incentiva la retention della cache VFS delle texture e libera preventivamente pagine fisiche contigue per l'inizializzazione dei driver grafici Vulkan (Turnip).

#### 2. Modelli 12 GB e 16 GB (Pro / Max)
```bash
echo 10 > /proc/sys/vm/swappiness
```
* **Scopo**: Inibisce quasi del tutto l'uso della memoria compressa zRAM. Con 12 o 16 GB di RAM fisica a disposizione, la compressione zRAM è superflua e rimuoverla scarica i core della CPU dai cicli di compressione/decompressione.

#### 3. Ripristino Automatico all'Uscita
All'uscita dall'emulatore o alla chiusura del servizio, i parametri tornano immediatamente ai default del kernel Android:
```bash
echo 60 > /proc/sys/vm/swappiness
echo 100 > /proc/sys/vm/vfs_cache_pressure
```

#### 4. CPU Floor per Emulatori Complessi
Per emulatori sensibili alla latenza dei thread audio e di emulazione JIT (NetherSX2, AetherSX2, Winlator), viene impostato un floor minimo della frequenza CPU al 40%, azzerato non appena l'app passa in background.

---

### E. Telemetria Wattaggio Reale HUD (`OverlayStats.kt`, `OverlayContent.kt`)
* L'overlay in-game non utilizza più formule stimate per il consumo in watt.
* Espone la lettura fisica istantanea campionata dal chip PMIC della batteria:
  $$\text{Wattaggio Reale} = \frac{|\text{current\_now}|}{1\,000\,000} \times \frac{\text{voltage\_now}}{1\,000\,000}$$
* Il dato viene formattato come `W: X.X` (in scarica) o `⚡X.X` (in ricarica).

---

### F. Compilazione, SDK Targeting & Ottimizzazione R8
* **SDK Targeting (`compileSdk = 35`, `targetSdk = 35`)**:
  * Pienamente allineato ai requisiti moderni di Android 15 (API 35) e alle linee guida di Google Play (`#pre13`).
  * `enableEdgeToEdge()` integrato nativamente nelle Activity Compose.
  * Servizio di background dichiarato con `foregroundServiceType="specialUse"` e `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` per l'automazione dei profili di gioco hardware.
* **Decomposizione Modulare del Servizio Foreground**:
  * `ForegroundAppMonitorService` snellito e decompresso mediante estrazione di coordinator dedicati:
    * `FanSessionCoordinator`: gestione completa del ciclo di vita della ventola, curve PI, idle-on-smart gate e loop rapido a 60 ms.
    * `BrightnessVolumeController`: isolamento delle interfacce hardware per luminosità root e volume `AudioManager`.
    * `GameplaySessionTracker`: tracciamento puro e testabile a livello JVM dei tempi di gioco attivi per-game.
* **Minificazione R8 Ottimizzata (Da 68.1 MB a 5.1 MB, -92.5%)**:
  * Regole ProGuard raffinate: eliminato il broad-keep ridondante su Compose, permettendo all'ottimizzatore R8 di sfruttare le consumer rules ufficiali di Jetpack Compose BOM.
  * Preservazione rigorosa dei modelli serializzati (`kotlinx.serialization`) e della riflessione su `ServiceManager` per `PServerBinder`.
* **Firma GPG e Integrità SHA-256 (CI/CD)**:
  * La pipeline CI genera automaticamente il file `SHA256SUMS` contenente gli hash crittografici di tutti gli APK.
  * Se configurata la chiave segreta `GPG_SIGNING_KEY` nei secrets del repository, la CI produce la firma staccata `SHA256SUMS.asc`.

---

## 3. Suite di Test e Validazione Continua

Il progetto include **411 test unitari automatici (100% passati)** con suite dedicate:
* `AutoTuneCapDetectionTest`: verifica del lock a 50 e 30 FPS, sblocco fast-uncap, isolamento persistenza, filtro anti-spike e avvio con clock al massimo.
* `DisplayControllerTest`: verifica della selezione divisori su 60 Hz e display $\ge 115\text{ Hz}$.
* `MemoryTunerTest`: verifica del parsing `/proc/meminfo`, classificazione modelli 8 GB vs 12/16 GB, generazione script, prevenzione falsi positivi (segment matching) e registrazione dinamica di emulatori custom.
* `GameplaySessionTrackerTest`: verifica del tracciamento tempo di gioco, pause, riprese e cambi applicazione.
* `PerformanceCommandBuilderOdin2Test`: verifica del tetto a 2.016 GHz su `policy7` con `chmod 444` e disattivazione di `adrenoboost`.
* `MegabonkThorFixtureTest` & `MegabonkOdin3FixtureTest`: regression test su tracce logcat reali registrate su hardware fisico.

---

## 4. Compilazione, Installazione e Verifica Integrità

### Prerequisiti
* JDK 17 o 21 (es. Android Studio JBR)
* Android SDK (API 35)

### Build da Terminale
```bash
# Esecuzione completa dei test unitari
./gradlew testDebugUnitTest

# Compilazione APK Debug
./gradlew assembleDebug

# Compilazione APK Release (Minificato R8 ~5.1 MB)
./gradlew assembleRelease
```
Gli APK generati sono posizionati in:
* `app/build/outputs/apk/debug/app-debug.apk`
* `app/build/outputs/apk/release/app-release.apk`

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
