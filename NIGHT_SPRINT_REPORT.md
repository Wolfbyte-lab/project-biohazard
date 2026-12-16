# Night Sprint — Relatório (branch experimental)

**Branch:** `exp/auto-night-sprint-mali` (isolada; a branch estável `pipa/base-limpa-mali` **não** foi tocada)
**Versão experimental:** `0.5.2-exp` / versionCode `43` (base: `0.5.1-mali` / 42)
**Alvo:** Redmi Note 14, Helio G99, Mali-G57 MC2, PanVK faux123, DXVK 2.6.9
**Divisão:** ~70% otimização/telemetria de desempenho, ~30% QoL/diagnóstico/interface.

> **Honestidade primeiro:** nenhum ganho de FPS é prometido ou provado neste sprint.
> O que entrou é (a) pré-aquecimento de disco que ataca espera de leitura, (b) telemetria
> térmica/de memória + teto de FPS adaptativo **opt-in e desligado por padrão**, e
> (c) ferramentas de diagnóstico/backup no Launcher. A prova de qualquer efeito é o log
> exportado do celular — sem esse log, tudo abaixo é hipótese rotulada como hipótese.

## Regras inegociáveis respeitadas

- **Resolução/swapchain/`ResizeBuffers` intocados** em todos os commits.
- **`re7.exe` não modificado** (nenhum patch no binário do jogo).
- **Proteções validadas mantidas:** VRAM 1800, `gplAsyncCache=False`,
  `minSwapchainLatency=False`, `mali_crash_log.txt` — nada disso foi removido ou afrouxado.
- Preset Mali, DXVK 2.6.9 e driver PanVK faux123 sem mudança de padrão.
- Toda string nova do Launcher em EN + DE (`values/` e `values-de/`).
- `python3 tools/audit_clean_tree.py` rodado e aprovado em cada item (zero bytes do jogo).
- Commits atômicos e descritivos, um item por commit, cada um programado + revisado
  (regra dos 2 agentes) antes de entrar.

## Commits do sprint

| Commit | Item | O que faz |
|---|---|---|
| `1d2982f` | base | Snapshot da árvore de trabalho 0.5.1-mali como base da branch exp (não é item do sprint). |
| `15eea05` | **A1** | Pré-aquecimento assíncrono de páginas (`posix_fadvise(POSIX_FADV_WILLNEED)`) em thread destacada nice+10, iniciada no `SDL_main` antes de carregar Vulkan/DXVK. |
| `1890f44` | **A1 fix** | Pré-aquece o diretório de cache Mesa **real** (`RE2_MESA_CACHE_DIR`/`MESA_SHADER_CACHE_DIR`), não um caminho legado vazio. |
| `9a2bd28` | **A2** | Telemetria térmica/de memória sempre ligada + teto de FPS adaptativo **opt-in** (toggle no Launcher, padrão OFF). |
| `e71ed72` | **B0 fix** | Correção da linha de base do cap aplicado + sentinela "sem teto" (cap 0) na política térmica. |
| `d23c884` | **B1** | Resumo da última sessão no Launcher + linha de veredito no cabeçalho do log diagnóstico exportado. |
| `7078e9b` | **B2** | Backup de saves em 1 toque (`.zip`) no Launcher, destino escolhido pelo usuário. |
| *(este)* | fechamento | Bump `0.5.2-exp`/43 + este relatório. |

### A1 — Pré-aquecimento assíncrono (`android/native/prefetch.c/.h`)

Thread destacada (nice+10) dispara `posix_fadvise(POSIX_FADV_WILLNEED)` em blocos de
16 MiB, em paralelo ao boot, para:

- `jit_cache` (maiores arquivos primeiro);
- cabeças dos `.pak` (96 MiB no total, metade por arquivo — hint no pak inteiro
  destruiria o page cache);
- caches DXVK (state/pipeline) e Mesa (diretório real, ver A1 fix);
- saves (mais novos primeiro, até 32 MiB).

JIT+DXVK dividem o orçamento `HP_PREFETCH_MAX_MB` (padrão 640 MiB);
`HP_PREFETCH_PAK_MB` ajusta o pak; `HP_PREFETCH=0` é o kill-switch.
Somente leitura; `.tmp` e não-regulares são pulados; categoria para em
`EINVAL`/`ENOSYS` (possível em FUSE) com errno logado.

**Hipótese (não provada):** reduz espera de disco no boot frio/primeira entrada de área.
Não ajuda térmica nem compilação JIT/shader. A prova é a linha `[prefetch]` no log.

### A2 — Telemetria térmica/memória + cap adaptativo opt-in

- **Telemetria sempre ligada, mudança de comportamento opt-in:** toggle
  "Thermal Adaptive Cap" no Launcher, **padrão OFF** (EN+DE, entra no resumo
  diagnóstico e vai como extra do intent).
- `Re7Activity` registra listener de status térmico do `PowerManager`
  (API 29 = minSdk; headroom via `getThermalHeadroom` na API 30+) e loga status
  inicial (+5 s de atraso, para o arquivo do `w64_log` já existir — abrir
  `runtime.log` cedo quebraria o archive/unlink do `SDL_main`) e toda mudança.
- `onTrimMemory` loga `[memory]` — só telemetria, **nenhum cache é derrubado**.
- Política adaptativa (`ThermalPolicy`, Java puro, testável no host):
  MODERATE limita o pacer ao vivo a `min(usuário, 48)`, SEVERE+ a `min(usuário, 30)`;
  downgrade imediato, upgrade só depois que o teto maior se sustenta por 60 s
  (re-tick de 5 s via Handler enquanto pendente); **nunca acima do cap do usuário**.
  Mudanças de cap pelo quick menu passam por `onUserFpsCap`, então subir o cap ao
  vivo não fura o teto enquanto quente.
- Aplicado só pelo caminho existente `nativeSetFpsCap`, e só quando o cap efetivo
  muda — precedência do `HP_FPS_LIMIT` e config semeada intactas.

### B0 fix — Linha de base do cap + sentinela sem-teto

O `initThermal` semeava `appliedCap` com o cap cru do intent/pref, enquanto a
`ThermalPolicy` limita a [10, 240]: cap fora da faixa (0 = sem teto, >240 pref velha)
fazia `appliedCap != effectiveCap` no primeiro `onStatus()` e disparava um
`nativeSetFpsCap` espúrio no boot — furando um override `HP_FPS_LIMIT` e limitando
sessão sem-teto a 10 fps. Correções:

- Linha de base = `thermalPolicy.userCap()` (já limitada); o único chamado nativo no
  boot é downgrade térmico adaptativo real.
- `applyThermalCap` só avança `appliedCap` depois que o JNI sucede (falha transitória
  tenta de novo no próximo status/tick em vez de constar como aplicado).
- Cap 0 (sentinela "sem teto" do pacer) é preservado em vez de subir pro piso de
  10 fps; usuário sem teto é limitado só pelo teto térmico (48 MODERATE / 30 SEVERE+);
  comparações de upgrade/downgrade cientes da sentinela (restaurar sem-teto ainda
  espera os 60 s); caps positivos continuam [10, 240]. Caps da UI (30/40/48/60)
  não são afetados.

### B1 — Resumo da última sessão + veredito no log

- Novo parser Java puro `LogSummary` (sem imports Android, testável no host) do
  `runtime.log`, só formatos nativos verificados: timestamps `[+MM:SS.mmm]`,
  `[stutter]` p50/p99/max, `[spike]` dt, `[dxgi]` presents/fps,
  `[thermal]` status/cap/adaptive, `[memory]` trim/low_memory, `[jit]` funções em
  cache, linha `[diag]` Render, marcadores `FatalAppExitW`/`DEVICE_LOST`/`FATAL`
  (contagem + até 3 exemplos truncados). Linha desconhecida é ignorada; seção
  ausente não aparece.
- Botão "Last Session Summary" (painel Advanced, ao lado de Copy/Export Log): lê a
  cauda limitada de 4 MiB em thread de fundo e mostra diálogo localizado (EN+DE) só
  com as seções registradas, nota de truncamento em log longo e "Copy summary".
- `appendDiagnosticHeader` agora prefixa `LogSummary.oneLine()` (duração, presents,
  pior p99/max, spikes, térmico máximo, trims de memória, jit em cache, fatais;
  `[log tail]` quando truncado) — log copiado/exportado já começa com o veredito.
- Somente leitura: nenhum setting/cache/save é tocado.

### B2 — Backup de saves em 1 toque

- Botão "Backup Saves (.zip)" ao lado do Last Session Summary (painel Advanced).
- Zippa os arquivos planos de save que o shim Steam escreve em
  `saveDir/W64_SAVEDIR` para destino escolhido pelo usuário via
  `ACTION_CREATE_DOCUMENT` (`re7-saves-YYYYMMDD-HHMMSS.zip`) — **sem permissão de
  armazenamento**, o backup pode sair do celular.
- Pula `.tmp` de escrita atômica em andamento, mantém `.bak`; fallback
  `userDir/steam_saves` vai junto sob `steam_saves/` quando é diretório diferente
  com saves — nada fica pra trás em silêncio.
- Limites de pré-varredura: >4096 arquivos ou >1 GiB falha com mensagem localizada
  em vez de zip parcial; saves vazios mostram dica localizada e nenhum seletor abre.
- Thread de fundo, feedback de status EN+DE (arquivos/KB + dica de restauração:
  descompactar na pasta de saves acessível indicada no Help), desabilitado enquanto
  uma importação está ocupada. Somente leitura.

## Como testar (um teste só)

1. Baixar o artefato da build experimental, descompactar e instalar **por cima**
   (sem limpar cache/dados). Confirmar no Launcher: **0.5.2-exp**.
2. Jogar a rota de estresse de sempre (save na entrada da área aberta/casa),
   celular descansado, HUD ligado, ~6 min.
3. Exportar o log e mandar. É esse log que decide tudo (métricas abaixo).
4. Opcionais, só se der vontade: abrir "Last Session Summary" e conferir se bate com
   a sessão; tocar "Backup Saves (.zip)" e guardar o zip; ligar "Thermal Adaptive
   Cap" numa sessão separada e comparar o comportamento quando esquentar.

Para voltar: instalar a 0.5.1-mali estável por cima. Nada neste sprint apaga ou
migra cache/save de forma irreversível (A1/B1/B2 são somente leitura; A2 com toggle
OFF só loga).

## Métricas para olhar no log exportado

- `[prefetch] ...` — arquivos/bytes/falhas/tempo por categoria (jit, pak, dxvk,
  mesa, saves) e `[prefetch] mesa_cache dir=... (src=...)` provando o diretório
  real. Falhas `EINVAL`/`ENOSYS` = FUSE recusando o hint (categoria para, sem dano).
- `[thermal] status=... headroom=... adaptive=... user_cap=... effective_cap=...`
  — status inicial e cada mudança; com o toggle OFF, `effective_cap` nunca se move.
- `[memory] trim_level=... avail=... threshold=... low_memory=...` — pressão de
  memória registrada (nenhum cache derrubado por isso).
- Primeira linha do log exportado = veredito de uma linha do `LogSummary`
  (duração, presents, pior p99/max, spikes, térmico máximo, trims, jit, fatais).
- `[stutter]`/`[spike]`/`[dxgi]` como sempre — comparar p50/p99/max e fps com o log
  da 0.5.1 na mesma rota/condições. Sem essa comparação pareada, **não** afirmar
  ganho nem perda.

## Verificações locais feitas (antes da CI)

- Testes de host (JDK 25): `ThermalPolicyTest` 36/36 (clamp/sentinela/tetos,
  adaptativo OFF nunca move, downgrade sem-teto + restauração com hold, subir cap
  quente, de/para sem-teto quente, flap reseta o hold); `LogSummaryTest` 24/24
  (log sintético nos formatos nativos exatos, timestamp >99 min, rejeição de linha
  lixo, vazio/null). A2 original: 16/16 antes do B0 ampliar a suíte.
- Harness de host do A1 fix: os 3 caminhos de resolução do diretório Mesa
  verificados (3 MiB reais advised, legado de 5 MiB ignorado com env setada,
  fallback sem env).
- Parse Java (7 arquivos), sintaxe/formato C do JNI, XML de strings válido com
  paridade EN/DE (222/222), `audit_clean_tree.py` aprovado em cada item.
- **Compilação Android completa é só na CI** (sem SDK local) — a build experimental
  é a prova de compilação; comportamento no aparelho só o log/sessão prova.

## Ressalvas honestas

- **Ganho de FPS: não provado.** A1 ataca espera de disco; se o gargalo da rota for
  GPU/JIT/térmica, o fps não muda. A2 com toggle OFF não muda comportamento nenhum.
- Cap adaptativo é **opt-in** justamente porque baixar o teto quando quente troca
  fps de pico por estabilidade térmica — quem decide é o dono, com log na mão.
- Pré-aquecimento consome page cache (orçamento padrão 640 MiB JIT+DXVK + 96 MiB de
  pak): em aparelho com pouca RAM livre pode expulsar outra coisa útil. Kill-switch
  `HP_PREFETCH=0` e orçamento ajustável existem por isso.
- Resumo da última sessão lê só a cauda de 4 MiB: sessão muito longa mostra nota de
  truncamento e os números são da cauda, não da sessão inteira.
- Backup de saves é cópia fiel dos arquivos planos atuais; restauração é manual
  (descompactar na pasta de saves) — não há restore automático neste sprint.
- Licença do PanVK faux123 embutido continua como na 0.5.1 (MIT alegada pelo README
  upstream, não confirmada de forma independente) — confirmar antes de distribuir
  publicamente. Nada mudou nisso aqui.
- Esta é uma branch **experimental**: nada foi commitado/pushado na estável, e a
  build é disparada com `publish_release=false` (só artefato, sem Release).
