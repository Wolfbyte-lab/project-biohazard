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


## Adendo 0.5.3-exp/44 — itens 1+4 do dono (sweep .pdata + cache embutido)

Base: log `re7-log-20261215-220304` (0.5.1-mali, `jitPrecompileAll=true`,
`loaded=239983`, `resume_next=190272`, progresso em arquivo parado em
189541/270706 = 70%, sessão encerrada aos ~10 s após `paused`).

### Diagnóstico (item 1 — sweep não completa/persiste)

- O checkpoint é *claim-ahead* (gravado antes de compilar o chunk, anti
  crash-loop de função veneno) e corria à frente do cache durável:
  chunks reivindicados e não compilados, batches não publicados e
  appends ainda não sincronizados quando o processo morre viravam
  **buracos permanentes** — o sweep chegava a 100% com funções faltando,
  e o `next` persistido nunca voltava neles.
- Contadores `published/skip_cached` eram por sessão (o cabeçalho mostrava
  19649 publicados para 189541 processados), o arquivo de progresso
  ficava até 15 s atrás do estado, o fsync do checkpoint a cada claim de
  64 entradas pagava preço de FUSE, e em background o sweep **parkava
  para sempre**; pior, o sinal presents/paused parava de ser alimentado
  após 600 s, deixando o duty refém de eventos de lifecycle.

### Correção (item 1)

- **Passe de verificação**: cada sessão examina todas as entradas uma
  vez — primeiro a cauda retomada `[next, entries)`, depois o prefixo já
  checkpointado `[0, next)`, onde entrada realmente cacheada é
  `skip_cached` barato e só buraco compila (reusa o cache, não recarrega
  nada). `verified=1` só é gravado com a fila inteira examinada sem stop
  e sem falha de append; morte durante a verificação retoma por
  `verify_next` com a mesma proteção anti-poison. Estado antigo (sem
  `verified`) agenda uma verificação em vez de declarar completo.
- Contadores cumulativos restaurados do estado; cap de funções não para
  mais o modo full; fsync do checkpoint no máximo a cada 10 s (forçado
  em background/fim — morte do processo preserva page cache); progresso
  no máximo ~2 s velho, com `phase=sweep|verify`.
- Background: sweep opt-in continua em 1 thread little a ¼ de duty
  (checkpoint+progresso forçados ao entrar), em vez de parkar; sinal
  presents/paused alimentado a cada 2 s pela vida do processo.

### Diagnóstico + correção (item 4 — cache embutido não funciona)

- A extração do asset só acontecia com `jit_cache` **totalmente vazio**:
  qualquer bookkeeping do sweep (`precompile_all.state/.progress/
  .cancel`) ou cache-stub de um primeiro boot crashado bloqueava para
  sempre; e uma tentativa falha era lembrada para sempre pelo tamanho
  do asset. Agora a condição é **payload utilizável**
  (`re2jit-*.bin` > 1 MiB), falha retenta após 30 min ou em versão nova
  (cancelamento do usuário não envenena), limpar o cache JIT esquece a
  tentativa e extrai na hora, e `onResume` re-checa.
- O arquivo do Drive é **TAR com nome .zip**: a CI convertia para o
  asset, mas o download dentro do app exigia PK e falhava sempre.
  Verificação e extrator agora farejam ZIP vs TAR (leitor ustar mínimo:
  prefix, GNU longname, pax path, checksum de header) com as mesmas
  regras de caminho/limites; `precompile_all.cancel` importado é
  removido (não desliga o sweep do aparelho) e arquivo sem payload JIT
  real é rejeitado.
- CI: conversão aceita cache aninhado em árvore de dados inteira,
  valida payload > 64 KiB, remove o cancel, `dxvk269_cache` opcional.

### Verificações locais do adendo

- `cargo test --locked --manifest-path jit/Cargo.toml --lib`: 20/20
  (3 novos: fila cauda+verificação cobre cada entrada uma vez nos
  números do log, transições de checkpoint/`verify_next`, estado antigo
  parseia como não-verificado e roundtrip).
- Leitor TAR testado em harness de host contra tar ustar, GNU e pax
  (nome longo), com tamanhos conferidos entrada a entrada.
- Conversão da CI testada com fixtures: TAR aninhado com saves+cancel
  (saves fora, cancel removido, payload presente) e ZIP sem dxvk.
- `audit_clean_tree.py` aprovado em cada commit. **Compilação Android
  completa continua sendo só a CI** (sem SDK local); comportamento no
  aparelho só o log prova: procurar `[jit-pre] start ... queue_total=`,
  `sweep_phase=verify`, `tag=complete`/`verified=1` e, numa instalação
  limpa ou após limpar o cache JIT, a extração do cache embutido.
- Resolução/swapchain/`ResizeBuffers` e `re7.exe` intocados; branch
  estável intocada; nada pushado sem ordem do dono.

## Adendo 0.5.4-exp/45 — itens 2+3 do dono (fundo animado + aba GameHub) e ressalvas do cache

### Item 2 — fundo da casa animado (`HeroBackgroundView`)

- Cena da casa à noite desenhada só com primitivas vetoriais de canvas
  (zero bitmap, zero peso de imagem no APK), nas cores do hero atual:
  lua crescente com nuvens derivando, estrelas cintilando, silhueta da
  casa com janelas âmbar tremulando, lamparina da varanda, árvores
  mortas, cerca quebrada, bandas de névoa derivando e partículas
  subindo.
- Barato pra Mali-G57: teto ~30 fps, paints/paths/tabelas
  pré-alocados, nenhuma alocação no `onDraw`; para quando sai da tela,
  pausa com a aba de configurações aberta ou o Launcher pausado, e
  vira um frame estático com redução de movimento do sistema
  (animator scale 0). Decorativo: sem toque, sem foco de acessibilidade.
- Enquadramento landscape: lua/telhado fora do HUD superior, primeiro
  plano cortado atrás do dock inferior. **Visual não provado no
  aparelho** — é interpretação vetorial da foto do Model 2, conferir no
  print do dono e ajustar composição se ele pedir.

### Item 3 — aba de configurações estilo GameHub

- O painel Advanced vira folha com abas **Graphics / Performance /
  Driver & Controls / Data & Cache / Tools**, linhas de lista em
  largura total, aba selecionada vermelha, mesmas cores verde-preto /
  osso / âmbar do hero. Voltar fecha a folha; cada aba guarda a
  posição de rolagem. Rótulos novos em EN+DE.
- Compatibilidade estrutural: os 38 botões existentes são os mesmos
  objetos reparentados nas páginas — listeners, chaves/valores de
  preferência e lógica de habilitar/desabilitar intactos. Só
  containers e estilo de linha são novos.

### Ressalvas do cache (revisão do item 4)

- **Sucesso registrado:** a importação aceita payload JIT > 64 KiB mas
  o teste de cache utilizável exige > 1 MiB, e sucesso nunca era
  gravado — cache válido pequeno lia como "sem cache" e o embutido
  re-extraía por cima a cada resume. Agora sucesso grava marcador
  (por pacote + geral, esquecido só ao limpar o cache JIT).
- **DXVK quente preservado:** importação automática não substitui mais
  um `dxvk269_cache` não-vazio do aparelho (pode estar quente de
  gameplay com o lado JIT sendo stub); replace manual/download
  confirmado continua trocando as duas pastas.
- **Cancel pegajoso:** cancelar uma importação automática fica
  registrado na mesma janela de 30 min da falha, em vez de reiniciar
  no próximo `onResume`; versão nova ou limpar o JIT tenta de novo.
- **TAR truncado é erro:** TAR cortado após uma entrada completa (sem
  marcador de fim) ou dentro de uma entrada agora falha com erro
  localizado de arquivo truncado na verificação e na extração, em vez
  de instalar cache parcial como sucesso.

### Verificações locais do adendo 0.5.4

- Parse Java (parser do JDK 25) de `Launcher.java` +
  `HeroBackgroundView.java`; XML de strings válido com paridade
  EN/DE 228/228, sem duplicatas; conferência de que os 38 botões de
  configuração estão nas abas (fora só hero/cancel/fechar).
- `audit_clean_tree.py` aprovado em cada commit. **Compilação Android
  completa continua sendo só a CI** (sem SDK local) e nada foi
  pushado: commits locais na branch exp aguardando revisão + ordem.
- Resolução/swapchain/`ResizeBuffers`, `re7.exe` e proteções validadas
  (VRAM 1800, `gplAsyncCache=False`, `minSwapchainLatency=False`,
  `mali_crash_log.txt`) intocados.

## Adendo 0.5.5-exp/46 — voltar fecha a folha de configurações

- A folha de configurações só tratava `onBackPressed`, mas com
  predictive back (gesto, padrão no targetSdk 35) o sistema entrega o
  voltar ao `OnBackInvokedCallback` — sem callback registrado no
  Launcher, deslizar pra voltar com a folha aberta saía do app em vez
  de fechar a folha.
- Correção espelhando a `Re7Activity`: callback registrado no
  `onCreate` (antes de qualquer retorno antecipado, API 33+),
  desregistrado no `onDestroy`, `enableOnBackInvokedCallback=true`
  explícito na activity do Launcher no manifest, e caminho único
  `handleBack()` pros dois gestos/botão: folha aberta fecha a folha;
  folha fechada sai do Launcher.
- Este push leva junto os itens locais 0.5.3-exp/44 e 0.5.4-exp/45
  (cache, fundo animado, aba GameHub) que ainda não estavam no remoto.
  Resolução/swapchain/`ResizeBuffers`, `re7.exe` e proteções validadas
  intocados. Prova é no aparelho: abrir Configurações avançadas,
  deslizar pra voltar e a folha fecha sem sair do app.
