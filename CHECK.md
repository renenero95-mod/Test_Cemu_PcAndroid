# CHECK — Sessioni 10–12 (0.21.0-quota)

## Cosa è cambiato
- Sorgenti **PE32 PowerPC** e **XEX2 con payload in chiaro** entrano nella pipeline completa (validazione → caricamento → estrazione → traduzione IR → ARM64 a 32 bit → pacchetto → validatore finale).
- Nuovo `GuestImage` (FX1/PE), `SourceImages`, `SourceKind.PE`; pacchetto `c2a-cgp/3` (`imageKind`, `addr32`, `image-pe.bin` legato per hash). Pacchetti vecchi restano validi (FX1).
- Viene tradotta la sezione eseguibile che contiene l'entry; le chiamate verso altre sezioni sono "target esterni" eseguiti dal fallback interprete (STRICT li rifiuta, BALANCED li accetta).
- App: "Create job" abilitato per FX1, PE e XEX2 (XEX2 non convertibile → FAILED con motivo esatto). Versione 0.19.0-pe (code 19).
- Doc: `docs/PE_PIPELINE.md`.

## Sessione 12 — quota pacchetti convertiti
- `PackageStore`: `markUsed`, `lastUsed`, `sizeOf`, `enforceQuota(maxBytes, keep)`: elimina i meno usati di recente (parità: più grande, poi id), mai quelli in `keep`; il marcatore `last-used` è fuori dai file legati a hash (integrità invariata).
- App: quota 2 GiB applicata dopo ogni job (il pacchetto appena creato non viene mai tolto), uso registrato a ogni Run/riuso, Settings mostra la quota. I sorgenti in libreria non vengono mai eliminati.
- 364 test OK (3 nuovi). **Non verificato:** comportamento nell'app su dispositivo (solo typecheck); quota non configurabile dall'utente.

## Sessione 11 — strato import PE
- Directory import PE standard (per nome/ordinale) → stub `li r0,N; sc; blr` a 0x7F000000, IAT riscritta (big-endian). Risolti solo i servizi del progetto `c2a_host` (`print_int`, `exit`); gli altri import sono **non risolti**: elencati per nome (evento `PE-IMPORTS`, manifest `importsUnresolved`, check FCV `imports` = WARN) e fermano l'esecuzione con numero di host call. Directory malformate rifiutate.
- Bug trovato dai test: l'IAT va scritta big-endian anche per PE con header little-endian.
- Mappa memoria `C2AIMG2` con lista import (legata a hash). 361 test OK (8 nuovi: esecuzione stub, import non risolto, ordinali, directory malformate, pipeline, manomissione).
- **Non** è un modello import Xbox 360: nessuna esportazione kernel; tabelle import XEX2 non parsate.

## Verifiche eseguite
- (Sessione 10) 353 test `:core` OK (13 nuovi in `PePipelineTest`: PE end-to-end su interprete/IR/ARM64-sim, XEX2 in chiaro, XEX cifrato/compresso rifiutati, PE x86 rifiutato, MZ senza PE = UNKNOWN, chiamata cross-sezione, cache/determinismo, manomissione immagine, manifest falso, blob rigoroso, FX1 invariato).
- Mutazione: codegen PE con modalità indirizzi sbagliata → 5 test falliscono (`FCV-NATIVE-REPRODUCIBLE`). Ripristinato e confrontato con cmp.
- Typecheck app contro stub OK; preflight e manifest rigenerati.

## NON verificato / limiti
- Nessun kernel/librerie Xbox 360 (`PE-NO-KERNEL`): import diversi da `c2a_host` fermano l'esecuzione. Layout import XEX2 non trovato in fonti pubbliche, non inventato.
- Nessuna rilocazione; solo base preferita. Immagini reali di console non verificate (solo fixture sintetiche); l'ipotesi "payload XEX = PE in memory layout" non è confermata.
- Nessuna decifratura/decompressione (mai implementata).
- ARM64 generato mai eseguito su hardware; build NDK/JNI e CI `build-apk-native` mai eseguiti da me.
- Significato di XEX1/XEX2 nel testo del progetto (D4) ancora aperto.
