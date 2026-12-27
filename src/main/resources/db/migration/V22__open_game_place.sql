-- O lugar digitado pelo organizador fica no próprio jogo. club_id só aponta para um clube cadastrado pela plataforma.
ALTER TABLE open_games ADD COLUMN place VARCHAR(255);
UPDATE open_games SET place = clubs.name FROM clubs WHERE clubs.id = open_games.club_id;
ALTER TABLE open_games ALTER COLUMN place SET NOT NULL;
ALTER TABLE open_games ALTER COLUMN club_id DROP NOT NULL;

-- Antes, cada lugar digitado virava um clube. Esses saem da lista (sem apagar nada): vieram de um jogo e ninguém os
-- administra nem usa. Os quatro clubes criados na V3 não foram digitados e continuam ativos.
UPDATE clubs
SET active = FALSE, exclusion_date = CURRENT_TIMESTAMP, update_date = CURRENT_TIMESTAMP
WHERE active
  AND city_id IS NULL
  AND address IS NULL
  AND whatsapp IS NULL
  AND logo_url IS NULL
  AND mp_user_id IS NULL
  AND payment_status = 'NOT_CONNECTED'
  AND name NOT IN ('Maranhão', 'Met Pad', 'Smart Pad', 'Inner Pad')
  AND EXISTS (SELECT 1 FROM open_games WHERE open_games.club_id = clubs.id)
  AND NOT EXISTS (SELECT 1 FROM club_admins WHERE club_admins.club_id = clubs.id)
  AND NOT EXISTS (SELECT 1 FROM club_coaches WHERE club_coaches.club_id = clubs.id) -- blocos e horários passam por aqui
  AND NOT EXISTS (SELECT 1 FROM day_blocks WHERE day_blocks.club_id = clubs.id)
  AND NOT EXISTS (SELECT 1 FROM invites WHERE invites.club_id = clubs.id)
  AND NOT EXISTS (SELECT 1 FROM club_photos WHERE club_photos.club_id = clubs.id)
  AND NOT EXISTS (SELECT 1 FROM availability_slots WHERE availability_slots.club_id = clubs.id);
