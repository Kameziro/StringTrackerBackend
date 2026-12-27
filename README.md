# Padel Match API (Quarkus)

Backend REST do app de matching de jogos de padel. O cliente mobile (Expo) **não fala com o Keycloak**: login, cadastro, refresh e logout passam por um BFF em `/api/auth/*`.

Contrato resumido: [`.specs/contracts/api-v1.md`](.specs/contracts/api-v1.md).  
Decisões de produto: [`.specs/STATE.md`](.specs/STATE.md).

## O que a API faz

- Cadastro e login de jogadores (BFF Keycloak + perfil local)
- Perfil com categoria (1–8), cidade, disponibilidade e avatar
- Grupos de jogadores (entrar/sair, papéis, avatar e banner)
- Jogos abertos por categoria e/ou grupo, com interesse e confirmação
- Lista de jogadores disponíveis hoje na mesma cidade e categoria
- Push via Expo Push API quando um jogo é publicado
- Proxy público de mídia (React Native Image não envia `Authorization`)

## Stack

| Camada | Tecnologia |
|--------|------------|
| Runtime | Java 21, Quarkus 3.20 |
| HTTP | RESTEasy Reactive + Jackson |
| Persistência | Hibernate ORM Panache, PostgreSQL 16, Flyway |
| Auth | Keycloak 26 (`quarkus-oidc`) + BFF password grant |
| Storage | S3: Cloudflare R2 em produção, S3Mock em desenvolvimento |
| Push | Expo Push API (`https://exp.host`) |
| Testes | JUnit 5, REST Assured, H2 em memória, `quarkus-test-security-jwt` |

## Arquitetura (visão rápida)

```
App Expo ──► POST /api/auth/login|register|refresh
                │
                ▼
           Quarkus BFF ──► Keycloak (realm stringtracker)
                │
                ▼
           JWT Bearer ──► /api/me, /api/games, /api/groups, …
                │
                ├── PostgreSQL (perfil, grupos, jogos)
                ├── R2 / S3 (imagens) ── proxy GET /api/media/{key}
                └── Expo Push API
```

Pacote base: `br.com.stringtracker`.

| Pacote | Responsabilidade |
|--------|------------------|
| `resource` | JAX-RS (`/api/...`) + mappers de erro |
| `service` | Regras de negócio |
| `repository` | Panache |
| `model` | Entidades JPA (`BaseEntity` com soft-delete) |
| `dto` | Request/response |
| `client` | REST clients (Keycloak Admin/Token, Expo) |

Todas as entidades herdam `BaseEntity` (`active`, `registration_date`, `update_date`, `exclusion_date`). Queries filtram `active = true`.

## Pré-requisitos

- JDK 21
- Maven 3.9+
- Docker + Docker Compose
- Cópia local de `.env` (veja abaixo)

## Subir o ambiente

```bash
cp .env.example .env
# Ajuste senhas. O secret do client stringtracker-api no .env
# deve bater com keycloak/realm-stringtracker.json (dev: stringtracker-api-secret).

# Postgres + S3Mock (fotos, bucket padelmatch-avatars)
docker compose up -d

# Stack completa (inclui Keycloak na 8180, realm importado):
docker compose --profile full up -d
```

| Serviço | URL |
|---------|-----|
| API | `http://localhost:8080` |
| Keycloak | `http://localhost:8180` (admin: `KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD`) |
| S3Mock (fotos) | `http://localhost:9090` |

Quarkus carrega `.env` automaticamente no `quarkus:dev`. O Compose usa o mesmo arquivo para Postgres e Keycloak.

### Rodar a API

```bash
mvn quarkus:dev
```

Base URL: `http://localhost:8080`

Dev UI (quando `quarkus:dev` está no ar): `http://localhost:8080/q/dev`.

### Testar o Pix do Mercado Pago em dev

O clube precisa estar conectado (token de teste do Mercado Pago cifrado com a `TOKEN_CIPHER_KEY` da API). Para o Pix de teste ser aprovado e confirmado sem pagar nem expor a API:

1. Suba a API com `MP_SANDBOX_PAYER_FIRST_NAME=APRO`: o pedido vai com `payer.first_name` "APRO" e o sandbox o aprova sozinho em alguns segundos. **Nunca defina em produção.**
2. Reserve a aula pelo app (a tela do Pix fica aguardando).
3. Simule o webhook, com a mesma `MP_WEBHOOK_SECRET` da API:

```bash
MP_WEBHOOK_SECRET=... node scripts/simulate-mp-webhook.mjs --latest
```

O script assina a notificação como o Mercado Pago e a reenvia enquanto o pagamento local estiver `PENDING` (até 30 s). A API lê o pedido no Mercado Pago, confirma a reserva e o app sai da tela do Pix. Cancelar a aula com 24h ou mais de antecedência faz o reembolso real no sandbox.

A entrega real do webhook (Mercado Pago → API) precisa de uma URL pública (túnel) cadastrada no painel e da chave secreta gerada lá.

## Variáveis de ambiente

Definidas em [`.env.example`](.env.example):

| Variável | Uso |
|----------|-----|
| `QUARKUS_HTTP_PORT` | Porta HTTP (padrão `8080`) |
| `POSTGRES_DB` / `POSTGRES_USER` / `POSTGRES_PASSWORD` | Banco da API e do container |
| `POSTGRES_JDBC_URL` | JDBC (`jdbc:postgresql://localhost:5432/stringtracker`) |
| `OIDC_AUTH_SERVER_URL` | Realm OIDC (`http://localhost:8180/realms/stringtracker`) |
| `OIDC_CLIENT_ID` / `OIDC_CLIENT_SECRET` | Client confidencial `stringtracker-api` |
| `OIDC_TOKEN_ISSUER` | Issuer esperado no JWT |
| `AUTH_KEYCLOAK_CLIENT_ID` | Client público do BFF (`stringtracker-expo`, password grant) |
| `KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD` | Admin do container + cadastro via Admin API |
| `KEYCLOAK_ADMIN_BASE_URL` | Base do Admin API (`http://localhost:8180`) |
| `S3_ENDPOINT` | Endpoint S3 das fotos (padrão: S3Mock em `http://localhost:9090`) |
| `S3_BUCKET` | Bucket (padrão `padelmatch-avatars`) |
| `S3_ACCESS_KEY_ID` / `S3_SECRET_ACCESS_KEY` | Token do R2 (dispensável em dev) |
| `S3_REGION` | Região (padrão `auto`, a do R2) |

O app nunca acessa o bucket: as imagens saem pelo proxy `GET /api/media/...`, no mesmo host da API (necessário no iPhone físico, onde o app não consegue autenticar o Image).

## Autenticação

Rotas públicas (`@PermitAll`): `/api/auth/*`, `/api/geo/*`, `/api/media/*`.  
Demais rotas exigem `Authorization: Bearer <accessToken>`.

### Usuários de desenvolvimento (realm importado)

| Username | Senha | Roles |
|----------|-------|-------|
| `free.player` | `free123` | `user` |
| `premium.player` | `premium123` | `user`, `premium` |

Criado no banco local (não vem do realm importado; some se o Keycloak ou o Postgres forem recriados):

| E-mail | Senha | Papel |
|--------|-------|-------|
| `admin.clube@stringtracker.local` | `admin123` | admin dos clubes Maranhão e Met Pad no painel (onde o `premium.player` é professor) |

### Login

```bash
curl -s -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"free.player","password":"free123"}'
```

Resposta:

```json
{
  "accessToken": "...",
  "tokenType": "Bearer",
  "expiresIn": 300,
  "refreshToken": "...",
  "refreshExpiresIn": 1800
}
```

### Cadastro, refresh e logout

```bash
# Disponibilidade de e-mail
curl -s "http://localhost:8080/api/auth/email-available?email=novo@exemplo.com"

# Cadastro (cria usuário no Keycloak + perfil local e já devolve tokens)
curl -s -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"novo@exemplo.com","password":"secret1","name":"Ana Silva","category":3,"cityId":1}'

# Refresh
curl -s -X POST http://localhost:8080/api/auth/refresh \
  -H "Content-Type: application/json" \
  -d '{"refreshToken":"<refresh>"}'

# Logout (invalida o refresh no Keycloak)
curl -s -X POST http://localhost:8080/api/auth/logout \
  -H "Content-Type: application/json" \
  -d '{"refreshToken":"<refresh>"}'
```

`register` exige `email`, senha (6–128), `name` (2–120), `category` (1–8) e `cityId`.

### Confirmação do e-mail e nova senha

Conta nova nasce com o e-mail não confirmado e recebe um link, válido por 3 dias. Nada fica bloqueado enquanto isso: a conta só não aparece na busca de aluno por e-mail. As contas anteriores a essa regra continuam aparecendo e recebem o link uma vez, no próximo login.

Quem esqueceu a senha (ou encontrou o próprio e-mail já cadastrado) pede um link em `/api/auth/password-recovery`. A troca encerra as sessões abertas e confirma o e-mail; uma conta desativada continua desativada.

Os links abrem páginas da própria API, no endereço de `account.public-base-url` (`ACCOUNT_PUBLIC_BASE_URL`). Usam o mesmo SMTP dos convites: sem ele, os links não chegam e só fica um aviso no log.

## API

Prefixo: `/api`. JSON UTF-8. CORS liberado em dev.

### Geo (público)

Usado no onboarding antes do login.

| Método | Rota | Notas |
|--------|------|-------|
| `GET` | `/api/geo/states` | Estados (UF) ordenados |
| `GET` | `/api/geo/cities?stateId=` | Obrigatório `stateId` |

### Auth (público)

| Método | Rota | Status típico |
|--------|------|----------------|
| `POST` | `/api/auth/login` | `200` / `401` / `502` |
| `POST` | `/api/auth/register` | `201` / `409` e-mail em uso / `502` IdP |
| `POST` | `/api/auth/refresh` | `200` / `401` sessão expirada |
| `POST` | `/api/auth/logout` | `204` |
| `GET` | `/api/auth/email-available?email=` | `{ "available": true }` |
| `POST` | `/api/auth/password-recovery` | `{ email }` → `202`, com ou sem conta. Um link a cada 15 minutos |
| `GET` / `POST` | `/api/auth/password-recovery`, `/password-reset`, `/email-confirmation` | Páginas HTML dos links |

### Perfil (`/api/me`)

| Método | Rota | Corpo / notas |
|--------|------|----------------|
| `GET` | `/api/me/profile` | `{ id, name, email, category, cityId, cityName, stateId, stateUf, availableToday, availableTodayAt, avatarUrl?, emailVerified }` |
| `PUT` | `/api/me/profile` | `{ name, category (1–8), cityId, availableToday }` |
| `POST` | `/api/me/profile/avatar` | `multipart` campo `file` (JPEG/PNG/WebP, máx. ~5 MB) |
| `POST` | `/api/me/email-confirmation` | Reenvia o link de confirmação: `202`; `204` se já confirmado; `429` antes de 5 minutos |
| `GET` | `/api/me/availability` | Slots semanais |
| `PUT` | `/api/me/availability` | `{ slots: [{ dayOfWeek (1–7), startTime, endTime, clubId? }] }` |
| `POST` | `/api/me/device-token` | `{ expoPushToken, platform (ios\|android\|web) }` → `204`. Só tokens do Expo; ficam os 10 aparelhos mais recentes |
| `DELETE` | `/api/me/device-token` | `{ expoPushToken }` → `204`. Chamar antes do logout, para o aparelho parar de receber os avisos |

### Clubes e jogadores

| Método | Rota | Notas |
|--------|------|-------|
| `GET` | `/api/clubs` | Clubes ativos por nome (seed: Maranhão, Met Pad, Smart Pad, Inner Pad). `page` e `size` opcionais (padrão e máximo 200) |
| `GET` | `/api/players?availableToday=true` | Mesma categoria e cidade do usuário autenticado. Sem `availableToday=true` devolve lista vazia. Exige perfil com categoria e cidade. |

### Convites e equipe do clube

| Método | Rota | Notas |
|--------|------|-------|
| `POST` | `/api/admin/clubs/{clubId}/admin-invites`, `.../coach-invites` | `{ email }`. Até 30 convites por clube em 24 horas e 1 minuto entre dois para o mesmo e-mail; acima disso, `422`. O limite do clube não vale para o admin da plataforma |
| `DELETE` | `/api/admin/clubs/{clubId}/invites/{inviteId}` | Cancela um convite pendente (`id` nas listas de `pendingInvites`) → `204` |
| `POST` | `/api/invites/{token}/accept` | Só a conta com o e-mail convidado; outra recebe `422` e o convite continua valendo |
| `GET` | `/api/platform/clubs/{id}/admins` | Admins e convites pendentes, para o admin da plataforma |
| `DELETE` | `/api/platform/clubs/{id}/admins/{userId}` | Só o admin da plataforma; o último admin não sai (`422`) |
| `DELETE` | `/api/platform/clubs/{id}/invites/{inviteId}` | Cancela um convite pendente → `204` |

O convite deixa de valer (`410`) se quem convidou perder o papel que permitia convidar. Desvincular um professor ou remover um admin invalida os convites pendentes dele naquele clube.

### Grupos

Papéis: `ADMIN` (criador), `MODERATOR`, `MEMBER`.

| Método | Rota | Notas |
|--------|------|-------|
| `GET` | `/api/groups` | Todos por nome, com `joined` e `memberCount`. `page` e `size` opcionais (padrão e máximo 100) |
| `GET` | `/api/groups?mine=true` | Só os que o usuário participa |
| `GET` | `/api/groups/{id}` | Detalhe + membros (`myRole`, `members[].role`) |
| `POST` | `/api/groups` | `{ name }` — cria e entra como admin. Até 10 grupos por usuário |
| `DELETE` | `/api/groups/{id}` | Só admin → `204`. Todos saem e as imagens são apagadas; os jogos já publicados continuam |
| `POST` | `/api/groups/{id}/join` | |
| `POST` | `/api/groups/{id}/leave` | Não pode sair se for o único admin |
| `POST` | `/api/groups/{id}/avatar` | Multipart `file` (admin/mod) |
| `POST` | `/api/groups/{id}/banner` | Multipart `file` (admin/mod) |
| `PUT` | `/api/groups/{id}/members/{userId}/role` | `{ role: ADMIN\|MODERATOR\|MEMBER }` (só admin) |

### Jogos abertos

Status: `OPEN`, `FULL`, `CONFIRMED`, `CANCELLED`.  
Interesse: `INTERESTED`, `DECLINED`, `CONFIRMED`, `REMOVED` (retirado pelo organizador). Só quem ocupa vaga aparece em `interests`.

| Método | Rota | Notas |
|--------|------|-------|
| `GET` | `/api/games` | Abertos visíveis: mesma categoria e cidade sem grupo **ou** jogos dos grupos do usuário. `page` e `size` opcionais (padrão e máximo 100) |
| `GET` | `/api/games?mine=true` | Jogos que o usuário organizou ou nos quais está, do mais novo para o mais antigo. Mesma paginação |
| `POST` | `/api/games` | Ver payload abaixo |
| `GET` | `/api/games/{id}` | Organizador, quem está no jogo e, até ele terminar, a mesma categoria e cidade (ou o grupo). Senão, `404`. Fora da lista de abertos, quem não está no jogo recebe `interests` vazio |
| `POST` | `/api/games/{id}/interest` | Mesma categoria/cidade; se o jogo for de grupo, precisa ser membro. Até 10 jogos futuros por jogador |
| `POST` | `/api/games/{id}/decline` | |
| `POST` | `/api/games/{id}/confirm` | Só o organizador |
| `DELETE` | `/api/games/{id}/players/{userId}` | Só o organizador, antes do horário: retira o jogador, que não volta a este jogo |

`POST /api/games`:

```json
{
  "place": "Met Pad",
  "startsAt": "2026-08-20T22:00:00Z",
  "endsAt": "2026-08-20T23:30:00Z",
  "category": 3,
  "capacity": 4,
  "groupId": null
}
```

- `place` — nome livre (clube/quadra), devolvido em `clubName`. `clubId` só vem preenchido quando o texto é o nome de um clube cadastrado pela plataforma.
- `startsAt` — no futuro, com até 180 dias de antecedência. O jogo dura no máximo 24 horas.
- Limites por organizador (`422`): 5 jogos abertos ao mesmo tempo e 10 publicados em 24 horas, contando os cancelados.
- `capacity` — opcional, 2–8 (padrão 4).
- `groupId` omitido/null → notifica jogadores da mesma categoria (push Expo).
- `groupId` preenchido → notifica só membros; o organizador precisa ser membro do grupo.

### Reserva de aula com Pix

`POST /api/lessons/bookings` segura a vaga por 10 minutos e devolve o Pix.

- **Limite por aluno:** no máximo 2 reservas aguardando pagamento ao mesmo tempo. Quem deixou 3 vencerem sem pagar nas últimas 24 horas também espera. Nos dois casos a resposta é `422` com a mensagem em texto. Reserva paga não conta, nem a que falhou no Mercado Pago.
- **Mercado Pago fora da transação:** a reserva é gravada, o provedor é chamado e só então o Pix é salvo. Se a chamada fica sem resposta, a vaga é liberada na hora e a conciliação (a cada minuto) repete a criação com a mesma chave para achar o pedido: ele é cancelado ou, se foi pago, devolvido.
- **Blocos semanais:** dois blocos do mesmo professor não podem se cruzar, nem em clubes diferentes (`409`). Nos cruzamentos que já existiam, só os horários em conflito deixam de abrir.

### Mídia (público)

`GET /api/media/{objectKey}` lê a foto do armazenamento S3 e devolve. Aceita:

- `users/{id}/avatar/{uuid}.{jpg\|png\|webp}`
- `groups/{id}/avatar/{uuid}.*` e `groups/{id}/banner/{uuid}.*`
- `clubs/{id}/logo/{uuid}.*` e `clubs/{id}/gallery/{uuid}.*`
- formato antigo, até ser convertido: `users/{id}/avatar.*`, `groups/{id}/avatar.*`, `groups/{id}/banner.*`, `clubs/{id}/logo.*`, `clubs/{id}/photos/{uuid}.*` e `avatars/users/...`

`404` se a foto não existe; `503` se o armazenamento não respondeu.

Cache: `Cache-Control: public, max-age=3600`.

O `avatarUrl` / `bannerUrl` devolvido pela API aponta para esse proxy (mesmo host), por exemplo:

`/api/media/users/1/avatar/0b6f7a52-5a0e-4d5e-9d0e-3f1f6c1b2a34.webp?v=…`

**Envio:** cada foto nova ganha uma chave nova, e a anterior é apagada depois que a URL nova é gravada. O tipo vem do conteúdo (JPEG, PNG ou WebP; outro ou corrompido dá `400`), e a foto é gravada sem metadados (local, data, aparelho), só com a orientação. Cada usuário envia até 40 fotos por hora (`media.uploads-per-hour`); acima disso, `422`. A API processa 8 envios ao mesmo tempo (`media.concurrent-uploads`); os demais esperam a vez por até 10 segundos e depois recebem `503`.

**Fotos antigas:** o `LegacyPhotoJob` as converte aos poucos, um minuto depois de a API subir e a cada hora. `MEDIA_LEGACY_CONVERSION_EVERY=off` desliga. Foto que não existe mais ou não é uma imagem válida fica como está, com um aviso no log.

## Erros HTTP comuns

| Status | Quando |
|--------|--------|
| `400` | Validação / regra de negócio (`BadRequestException`) |
| `401` | Credenciais inválidas, conta com ação pendente no Keycloak (ex.: trocar a senha) ou JWT ausente |
| `403` | Sem permissão (ex.: confirmar jogo sem ser organizador) |
| `404` | Recurso ou arquivo de mídia inexistente |
| `409` | E-mail já cadastrado |
| `502` | Keycloak indisponível |

## Banco (Flyway)

Migrações em `src/main/resources/db/migration/`. Rodam no start (`quarkus.flyway.migrate-at-start=true`). Hibernate **não** gera schema (`database.generation=none`).

| Versão | Conteúdo |
|--------|----------|
| V1 | Schema legado (users / rackets) |
| V2 | Colunas de auditoria em `BaseEntity` |
| V3 | Padel Match: categoria, clubes, jogos, disponibilidade, device tokens |
| V4 | Remove rackets/sessões (produto só matching) |
| V5–V10 | Grupos, estados/cidades + seed, avatar de usuário, avatar/banner de grupo, papéis |
| V22–V23 | Lugar digitado no próprio jogo (os clubes criados só por texto são desativados) e contagens por jogador |

Seed de clubes (V3) e estados/cidades (V7) entra na primeira subida.

## Testes

```bash
mvn test
```

Perfil `%test`: Postgres temporário via Quarkus Dev Services (precisa de Docker), Flyway limpa e reaplica, OIDC desligado, JWT de teste via `quarkus-test-security-jwt`. Integração nativa (`-Pnative`) está no `pom.xml` mas ITs vêm desligados por padrão (`skipITs`).

## Deploy (VPS)

`docker-compose.prod.yml` sobe tudo em containers e publica só a API, em `127.0.0.1:8080`; Postgres e Keycloak ficam na rede interna, e as fotos, no Cloudflare R2. O Nginx do host termina o HTTPS de `padel.kameziro.com.br` e encaminha para a API (`deploy/nginx/`). O realm de produção (`realm-stringtracker.prod.json`) não tem usuários de teste e lê o secret da API do `.env`.

Na VPS (Ubuntu com Docker, Nginx e certbot), com o DNS apontando para ela:

```bash
git clone https://github.com/Kameziro/StringTrackerBackend.git /opt/padelmatch && cd /opt/padelmatch
cp .env.prod.example .env   # preencha os secrets (openssl rand -hex 24) e o R2 (abaixo)
docker compose -f docker-compose.prod.yml up -d --build
certbot certonly --nginx -d padel.kameziro.com.br
ln -s /opt/padelmatch/deploy/nginx/padel.kameziro.com.br.conf /etc/nginx/sites-enabled/padel
nginx -t && systemctl reload nginx
```

### Usuário do banco

Em produção a API acessa o Postgres como `stringtracker_api`, que só lê e grava linhas do banco da aplicação: não cria, altera nem apaga tabelas e não conecta no banco do Keycloak. O dono do banco (`POSTGRES_USER`) fica com as migrações e o Keycloak. A cada deploy, nesta ordem (`deploy/deploy.sh`):

1. `api-migrate` aplica as migrações como dono do banco e sai. Se falhar, o deploy para e a API no ar continua. Isso vale pelo `deploy.sh`; um `up -d` direto remove a API antiga antes de esperar a migração.
2. `db-api-role` (`deploy/db/api-role.sh`) cria o usuário, atualiza a senha com a do `.env` e libera as tabelas novas.
3. `api` sobe sem rodar migrações e sem a senha do dono.

**VPS que já existe:** antes do deploy, acrescente `API_DB_PASSWORD` ao `/opt/padelmatch/.env` (`openssl rand -hex 24`). Sem ela o deploy para antes de trocar qualquer container. O primeiro deploy com esta mudança ainda roda o `deploy.sh` antigo, que faz só o `up`: acompanhe-o. Para trocar a senha, mude o `.env` e refaça o deploy.

Em desenvolvimento nada muda: a API usa `POSTGRES_USER` e roda as migrações ao subir.

### Proteção contra força bruta

- **Por conta (Keycloak):** depois de 10 senhas erradas a conta fica bloqueada por 1 minuto; se os erros continuam, bloqueia de novo, por até 15 minutos. Quem já está logado continua. Durante o bloqueio, a senha certa também recebe `Usuário ou senha inválidos`: o Keycloak não revela que a conta está bloqueada.
- **Realm que já existe:** o `--import-realm` só vale na primeira subida, então o serviço `keycloak-config` aplica essas opções a cada deploy (`keycloak/apply-realm-settings.sh`). Mudou um valor, mude também nos JSON do realm. Confira com `docker compose -f docker-compose.prod.yml logs keycloak-config`.
- **Por IP (Nginx):** acima do limite a resposta é `429`. Em IPv6 conta o prefixo `/64`, que é o que cada cliente recebe. O painel do clube chama a API a partir da própria VPS e fica fora desses limites. Se o IP da VPS mudar, atualize o bloco `geo` em `deploy/nginx/padel.kameziro.com.br.conf`.

| Rotas | Limite | Folga |
| --- | --- | --- |
| `login`, `register`, `email-available`, `password-recovery`, `password-reset` e o cadastro pelo convite | 30 por minuto | 20 |
| outras de `/api/auth`, `/api/invites`, webhook e envio de fotos | 5 por segundo | 100 |
| `/api/media` (fotos) | 20 por segundo | 200 |

- **Corpo da requisição (Nginx):** até 64 KB; só as rotas de envio de foto aceitam 10 MB. Uma rota nova que receba arquivo precisa entrar na `location` delas.
- **Cache de fotos (Nginx):** as fotos ficam até 1 hora em `/var/cache/nginx-padel-media` (500 MB no máximo), então uma foto apagada ainda pode abrir pelo link antigo durante esse tempo.

### CI/CD

`.github/workflows/ci.yml` roda `mvn verify` em todo push e PR. Em push na `main`, se os testes passam, o job `deploy` entra na VPS como o usuário `deploy` (sem root, no grupo `docker`, dono de `/opt/padelmatch`) com a chave do secret `DEPLOY_SSH_KEY`. Em `~deploy/.ssh/authorized_keys` essa chave tem `command="/opt/padelmatch/deploy/deploy.sh",restrict`: só consegue rodar o script, que avança o checkout para `origin/main` e refaz a stack. Mudanças em `deploy/nginx/` precisam de reload manual do Nginx, como root.

### Fotos no Cloudflare R2

Em produção as fotos ficam num bucket **privado** do R2. A API lê e grava com um token que só acessa esse bucket e serve as imagens em `/api/media/...`; nada precisa ser público no Cloudflare.

Cada ambiente tem o seu bucket e o seu token. As fotos ficam em pastas com o id (`users/1/avatar/`), então dois bancos no mesmo bucket misturariam as fotos um do outro.

| Ambiente | Bucket | Onde ficam as chaves |
|----------|--------|----------------------|
| Desenvolvimento | nenhum (S3Mock) ou `padelmatch-dev` | `.env` local |
| Homologação, quando existir | `padelmatch-homolog` | `.env` do servidor de homologação |
| Produção | `padelmatch-avatars` | `/opt/padelmatch/.env` na VPS, e em nenhum outro lugar |

**Criar o bucket e o token de produção** (painel do Cloudflare → R2; para os outros ambientes, repita com o nome do bucket deles):

1. Ative o R2 na conta. O Cloudflare pede um meio de pagamento, mesmo dentro da cota grátis.
2. **Create bucket**: nome `padelmatch-avatars`. Não ligue o acesso público.
3. **Overview → Account Details → API Tokens → Manage → Create Account API token**: permissão **Object Read & Write**, só para esse bucket.
4. Copie para o `/opt/padelmatch/.env` da VPS (o Secret só aparece uma vez):

```bash
S3_ENDPOINT=https://<id da conta>.r2.cloudflarestorage.com   # sem o nome do bucket no fim
S3_BUCKET=padelmatch-avatars
S3_ACCESS_KEY_ID=...
S3_SECRET_ACCESS_KEY=...
```

Sem essas variáveis o deploy para antes de trocar qualquer container.

**Sair do MinIO na VPS** (uma vez só). Deixe as `MINIO_*` no `.env` até o fim. Com a branch já no GitHub e antes do merge na `main`:

```bash
cd /opt/padelmatch && git fetch origin
git show origin/<branch>:deploy/copy-photos-to-r2.yml > /tmp/copy-photos.yml
docker compose --env-file .env -f /tmp/copy-photos.yml run --rm copy
```

Precisa terminar com `Pronto: N fotos do MinIO, todas no R2.` Depois:

1. Faça o merge. O deploy sobe a API lendo do R2; o container do MinIO continua rodando, já sem uso.
2. Repita a cópia, para levar as fotos enviadas entre a primeira cópia e o deploy. Ela não passa por cima de foto mais nova no R2.
3. Abra fotos antigas e envie uma nova pelo app.
4. Com tudo certo, pare o MinIO: `docker rm -f padelmatch-minio-1 padelmatch-minio-init-1`. O volume `padelmatch_minio` continua como backup; apague-o só quando não precisar mais voltar atrás.

Para voltar atrás, reverta o commit: a versão anterior lê o volume `padelmatch_minio`. Fotos enviadas depois da troca existem só no R2.

Em desenvolvimento, o `docker-compose.yml` usa o [S3Mock](https://github.com/adobe/S3Mock) no lugar do R2. Ele não confere credenciais: não use em produção.

O console do Keycloak não é exposto. Para usá-lo, publique `127.0.0.1:8180:8180` no serviço `keycloak` e abra um túnel: `ssh -L 8180:localhost:8180 root@<vps>`.

## Estrutura do repositório

```
.
├── docker-compose.yml          # postgres, s3 (S3Mock), keycloak (profile full)
├── docker-compose.prod.yml     # produção: + api em 127.0.0.1:8080, sem portas internas expostas
├── deploy/copy-photos-to-r2.yml # cópia única das fotos do MinIO antigo para o R2
├── deploy/db/                  # usuário restrito da API no Postgres
├── deploy/nginx/               # site do Nginx do host (HTTPS + proxy para a API)
├── Dockerfile                  # imagem da API (JVM)
├── keycloak/realm-stringtracker.json
├── keycloak/realm-stringtracker.prod.json
├── .env.example
├── .env.prod.example
├── pom.xml                     # artifact stringtracker-api
├── .specs/
│   ├── contracts/api-v1.md
│   └── STATE.md
└── src/main/java/br/com/stringtracker/
    ├── resource/
    ├── service/
    ├── repository/
    ├── model/
    ├── dto/
    └── client/
```

## Troubleshooting

- **401 no login com Keycloak no ar** — confira `OIDC_*` e `AUTH_KEYCLOAK_CLIENT_ID=stringtracker-expo`. O client da API precisa do secret igual ao do realm.
- **502 no login/cadastro** — Keycloak ainda não subiu ou realm não importou. Espere o health do Postgres e o log `Keycloak ... started`.
- **Imagem não abre no celular** — use a URL de `/api/media/...` (mesmo host da API). Não aponte o app direto para o S3.
- **Foto responde 503** — a API não conseguiu falar com o S3; o motivo está no log (`Falha ao ler do armazenamento`). Em produção, confira as `S3_*`: o `S3_ENDPOINT` não leva o nome do bucket no fim. Em dev, `docker compose up -d s3`.
- **API também em container em dev** — use `S3_ENDPOINT=http://s3:9090`, na mesma rede do compose.
- **`Complete seu perfil com a categoria`** — `GET /api/players` e `POST /api/games` exigem categoria e cidade no perfil.
