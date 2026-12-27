-- Quantos avisos de entrada e saída deste jogador o organizador já recebeu: entrar e sair várias vezes não repete o push.
ALTER TABLE game_interests ADD COLUMN organizer_pushes INT NOT NULL DEFAULT 0;

-- A cidade fica no jogo: quem foi avisado continua vendo o jogo mesmo que o organizador mude de cidade depois.
ALTER TABLE open_games ADD COLUMN city_id BIGINT;
UPDATE open_games SET city_id = users.city_id FROM users WHERE users.id = open_games.organizer_id;
ALTER TABLE open_games ADD CONSTRAINT fk_open_games_city FOREIGN KEY (city_id) REFERENCES city (id);

-- Contagens por usuário feitas a cada entrada em jogo e criação de grupo.
CREATE INDEX idx_game_interests_user_id ON game_interests (user_id);
CREATE INDEX idx_player_groups_created_by_id ON player_groups (created_by_id);
