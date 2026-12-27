package br.com.stringtracker.model;

public enum GameInterestStatus {
    INTERESTED,
    DECLINED,
    CONFIRMED,
    /** Retirado pelo organizador: não volta a este jogo. */
    REMOVED;

    /** Ocupa vaga no jogo. */
    public boolean isIn() {
        return this == INTERESTED || this == CONFIRMED;
    }
}
