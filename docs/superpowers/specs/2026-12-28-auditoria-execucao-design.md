# Auditoria de execucao de relatorio e SQL

## Por que

Investigar quem rodou o que. Em 28/12/2026 nao deu para responder o que aconteceu em 10/12: o
`admin_audit_logs` nao guarda execucao de relatorio nem SQL pela API, e os logs de container e do
Loki ja tinham expirado.

## Objetivo

Para cada execucao: quem foi (usuario, IP, token de IA quando houver), a consulta que rodou de fato,
quando, com quais parametros e se deu certo.

Fora: envios agendados (ja ficam em
`email_schedule_executions`), limpeza automatica da tabela (estimativa de 15 a 120 MB/ano).

## Abordagens

- **A. Chamada explicita a `AdminAuditService.log` em cada ponto (escolhida).** Mesmo padrao do
  `AiQueryService`; cada evento sabe o relatorio, os parametros e o SQL final.
- B. Filtro HTTP em `/api/db/**`: cobre tudo, mas so ve URL e usuario, nao o SQL final nem o
  resultado, e enche a tabela com chamadas de catalogo.
- C. Anotacao `@Audited` com AOP: mesmo resultado da A com uma camada a mais, sem ganho para ~9 pontos.

## Desenho

**Quem:** `actor_user_id`/`actor_email` ja vem do `SecurityContext` (SSO, senha e token de IA, que
entra como o dono). `AdminAuditService.log` passa a acrescentar `clientIp` da requisicao atual
(primeiro `X-Forwarded-For`, senao `remoteAddr`, mesma regra do `AuthController`) quando houver
requisicao e o evento ainda nao trouxer `clientIp`.

**Eventos novos.** So a consulta e os parametros (decisao de 28/12): PDF e Excel nao entram, porque
sempre vem depois de um `run` com os mesmos parametros, que ja fica gravado. Grava depois que a
consulta roda; tentativa que falha nao grava. SQL cortado em 4.000 caracteres.

| Acao | Onde | details |
|---|---|---|
| `REPORT_RUN` | `ReportService`: `run`/`runVersion` (so pagina 0), `compare`/`compareVersion` | `relatorio`, `versao` (nulo = publicada), `modo` (`tela`/`comparacao`), `sql` (final, com parametros aplicados), `params` |
| `REPORT_RUN` | `AiReportService.preview` | os mesmos, com `modo` `previa_ia` e `token` |
| `SQL_QUERY` | `SqlMetadataController`: `/query` (so pagina 0) e `/query/all` | `sql` (como enviado) |

Ficam sem registro: `runAll` (carregar tudo / Excel), `generatePdf`, `generateVersionPdf`,
`AiReportService.pdf` e `runScheduled`.

`targetType`/`targetId`: `REPORT` + id do relatorio; `SQL` + nulo.

## Deixado para quem implementa

- Como obter o SQL final em cada caminho (`execution.query` no `ReportService`, `rendered` no
  `AiReportService`).

## Login via SSO

Acrescentado em 28/12: `AUTH_SSO_LOGIN` uma vez por autenticacao no Keycloak (chave usuario + `auth_time`). Ver Task 4 do plano.

## Testes

Relatorio com sucesso (SQL final e parametros gravados), consulta que falha nao grava, pagina > 0
nao grava, `runAll` nao grava, SQL pela API grava, IP entra no details.
