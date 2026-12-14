# Handoff - DSpace Test-Graph / Selective Test Execution

Documento per riprendere il lavoro in una sessione pulita con un altro agente.

- **Data:** 2026-12-14
- **Repository:** `/home/vins/dev/projects/DSpace7/dspace-tcg-phase0`
- **Branch:** `task/test-class-graph-phase0` (branch di default del fork)
- **Remote di lavoro:** `vins-fork` = `git@github.com:vins01-4science/DSpace.git`
- **Tip locale:** il commit docs più recente sopra `4b5680fef03`;
  **remoto fermo a `b8e956af529`** (force-push del 2026-12-13).
- **Working tree:** pulito salvo note locali non tracciate alla radice:
  `A2-REFERENCES.md`, `ROUND3-ADVERSARIAL-REVIEW.md`, `ROUND4-FIX-PLAN.md`.

## 1. Stato in breve

Ondate di sviluppo TDD con review avversariale completate in questa sessione
(2026-12-13/14): MF-09 chiuso nel scheduler; M4 integrato in `WaveExecutor`;
M5 shadow/replay costruito; M3 nello scheduling; consumer del piano M6 dietro
flag; merge-patch sganciato dal successo dei test; provenance e `.sql` chiusi.
Verifica sull'albero combinato: **525 test JUnit verdi**, harness
`run-local-checks.sh` **207 PASS / 0 FAIL**, probe merge-patch tutta verde.

## 2. Cosa è stato consegnato (con evidenza nei docs)

| Area | Stato | Dettaglio |
| --- | --- | --- |
| MF-09 (M2) | FIXED-IN-TREE | Verdetti per classe dai report Surefire/Failsafe, purge anti-stantii, confinamento path, cap 64 MB, merge per precedenza |
| M4 | integrato | `WorkerPool` nel `WaveExecutor`, lock risorse, `ReportAggregator`, `TestReportLocator` condiviso, durata processo |
| M5 | primitive + workflow | `ReplayHarness`, `ShadowReportCommand`, `shadow-validation.yml` campionato e fail-open, protocollo pre-registrato |
| M3 | nello scheduling | Formula SPEC §5.3, enrichment risk/flaky, retention, caller `ExecuteCommand --history` |
| M6 | consumer dietro flag | `ExecuteCommand` esegue il piano, metriche e risultati JSON, upload artifact; `TEST_GRAPH_PLAN` default `false` |
| MF-04 | FIXED | Baseline pubblicata anche se i test falliscono; il job fallisce alla fine |
| MF-03/16/18 | FIXED / FIXED-IN-TREE / documented | `.sql` → reactor completo; diff `built-from` ∪ base PR; ruolo di `gate-integrity` esplicitato |

## 3. Lavoro aperto, in ordine di priorità

1. **M0 gate** (MF-05): decisione di packaging, savings target, misura
   analysis-vs-bootstrap, recall/selection-ratio baseline.
2. **Shadow/replay misurato**: eseguire il corpus registrato e pubblicare il
   bound di recall (M5 DoD 0 FN inspiegati, 99% Clopper-Pearson).
3. **Verifica live del piano**: abilitare `TEST_GRAPH_PLAN=true` su una PR
   throwaway e controllare gli artifact `execution-plan`/`execution-results`.
4. **Risorse IT condivise**: resolver di produzione, lock nel consumer,
   suite di collisione IT (M4 DoD).
5. **MF-11**: pickup merge-patch e fallback full-suite con baseline v1.
6. **Estensioni non classificate** (`.ftl` ecc.), path con quoting git,
   cancellazione/retry del workflow, difesa in profondità su `gate-integrity`.

## 4. Comandi locali

```bash
# scheduler Java (Maven module)
mvn -f tools/test-graph/pom.xml test

# harness completo (index + spring + AC + SQL + shadow + provenance)
bash tools/test-graph/tests/run-local-checks.sh

# probe merge-patch
bash tools/test-graph/tests/run-merge-patch-checks.sh
```

## 5. Trappole note

- Non usare `-pl` per build/test DSpace: il test environment si genera solo dal
  reactor root. Il modulo `tools/test-graph` ha un pom proprio e si builda con `-f`.
- Ogni nuovo file Java deve avere l'`@author` con l'handle utente.
- `tools/`/`.github/`/`pom.xml` toccano `gate-integrity` e la code-owner review.
- Il branch remoto è protetto: push solo con bypass (regole repository admin).
- `ctx_execute`/`ctx_batch` falliscono con `context.db schema is version 10,
  expected 6`; la shell intercetta i comandi con `mvn`: mettere il comando in uno
  script `/tmp` con output su file e leggere solo il riepilogo.
- I subagent possono scrivere nell'albero principale anche se istruiti a usare
  un worktree: verificare sempre `git status` in entrambi prima di consolidare.

## 6. Dove sono i dettagli

- `tools/test-graph/docs/STATUS.md` - stato per milestone, prossime azioni, blocker.
- `tools/test-graph/docs/OPEN-FINDINGS.md` - registro finding con severità.
- `tools/test-graph/docs/TRACEABILITY.md` - SPEC -> PLAN -> TEST e gap.
- `tools/test-graph/docs/BASELINE.md` - architettura e metriche.
- `tools/test-graph/docs/VALIDATION-PROTOCOL.md` - protocollo M5 pre-registrato.
- `tools/test-graph/docs/SPEC.md`, `PLAN.md` - documenti normativi.
