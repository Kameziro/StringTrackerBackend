-- Quantos avisos de entrada e saída deste jogador o organizador já recebeu: entrar e sair várias vezes não repete o push.
ALTER TABLE game_interests ADD COLUMN organizer_pushes INT NOT NULL DEFAULT 0;

-- Contagens por usuário feitas a cada entrada em jogo e criação de grupo.
CREATE INDEX idx_game_interests_user_id ON game_interests (user_id);
CREATE INDEX idx_player_groups_created_by_id ON player_groups (created_by_id);
