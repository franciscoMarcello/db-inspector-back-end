# Troca da jjwt pelo JWT do Spring Security

## Por que

A jjwt (0.12.6, ultima versao 0.13.0 de ago/2025) tem alerta alto sem correcao (GHSA-j78m-9g88-c867) e
esta parada. O Spring Security 7.0.9, ja no projeto, traz `spring-security-oauth2-jose` (Nimbus 10.4),
mantido e sem alerta aberto nessas versoes.

## Objetivo

Mesmo comportamento de autenticacao, sem a jjwt. Nao-objetivo: adotar o resource server completo do
Spring (mexeria na SecurityConfig, nos tokens de IA e no login local).

## Abordagens

- **A. Trocar so a biblioteca dentro dos dois servicos (escolhida).** Filtro e SecurityConfig iguais.
- B. `oauth2ResourceServer` do Spring: troca o filtro inteiro e o fluxo de token local/IA; risco alto
  para ganho pequeno.
- C. `NimbusJwtDecoder.withJwkSetUri` no Keycloak: troca o cliente HTTP (timeout proprio) e o controle
  de recarga do JWKS testado hoje; sem ganho real sobre manter o carregamento atual.

## Desenho

- Dependencia: entra `org.springframework.security:spring-security-oauth2-jose` (versao do BOM); saem
  `jjwt-api`, `jjwt-impl`, `jjwt-jackson` e o `allow-ghsas` do workflow de dependency review.
- `KeycloakJwtService`: mantem `RestClient`, recarga no maximo a cada 30 s e filtro `use=sig`. JWKS lido
  com `JWKSet.parse`; validacao com `NimbusJwtDecoder.withPublicKey(...).signatureAlgorithm(RS256)` +
  `JwtIssuerValidator` + `JwtTimestampValidator(30 s)` com o `Clock` injetado; `azp` e `typ` conferidos
  como hoje. `validate` devolve `Map<String, Any>` (claims).
- `JwtService`: `NimbusJwtEncoder`/`NimbusJwtDecoder` com a chave HMAC. Algoritmo pelo tamanho da chave,
  como a jjwt: >= 64 bytes HS512, >= 48 HS384, senao HS256 (tokens em uso continuam validos no deploy).
  Sem tolerancia de relogio, como hoje. `parseAccessToken` devolve `Jwt`.
- `KeycloakUserService.principalFor` e `JwtAuthenticationFilter` recebem `Map<String, Any>`.

## Testes

Os 10 testes do `KeycloakJwtServiceTest` continuam, com tokens gerados pela Nimbus. Novo
`JwtServiceTest` de caracterizacao, verde antes e depois da troca.
