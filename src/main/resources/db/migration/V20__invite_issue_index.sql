-- O limite de convites do clube conta os emitidos nas últimas 24 horas a cada novo convite.
CREATE INDEX idx_invites_club_registration ON invites (club_id, registration_date);
