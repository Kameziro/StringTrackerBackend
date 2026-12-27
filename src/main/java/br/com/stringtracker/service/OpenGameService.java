package br.com.stringtracker.service;

import br.com.stringtracker.dto.CreateOpenGameRequest;
import br.com.stringtracker.dto.OpenGameResponse;
import br.com.stringtracker.dto.PlayerResponse;
import br.com.stringtracker.model.GameInterest;
import br.com.stringtracker.model.GameInterestStatus;
import br.com.stringtracker.model.OpenGame;
import br.com.stringtracker.model.OpenGameStatus;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.GameInterestRepository;
import br.com.stringtracker.repository.OpenGameRepository;
import br.com.stringtracker.repository.UserRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@ApplicationScoped
public class OpenGameService {

    @Inject
    OpenGameRepository openGameRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    GameInterestRepository gameInterestRepository;

    @Inject
    UserRepository userRepository;

    @Inject
    GroupService groupService;

    @Inject
    ExpoPushService expoPushService;

    @Inject
    Clock clock;

    private static final int MAX_UPCOMING_GAMES = 5;
    private static final int MAX_GAMES_PER_DAY = 10;
    private static final int MAX_UPCOMING_INTERESTS = 10;
    /** Avisos de entrada e saída por jogador e jogo: entrar e sair duas vezes. */
    private static final int MAX_ORGANIZER_PUSHES = 4;
    private static final Duration MAX_ADVANCE = Duration.ofDays(180);
    private static final Duration MAX_DURATION = Duration.ofHours(24);
    private static final int MAX_TEXT_IN_PUSH = 60;

    private static final DateTimeFormatter DAY_AND_TIME = DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm");

    @Transactional
    public OpenGameResponse create(User organizer, CreateOpenGameRequest request) {
        if (organizer.getCategory() == null) {
            throw new BadRequestException("Complete seu perfil com a categoria antes de criar um jogo");
        }
        if (organizer.getCity() == null) {
            throw new BadRequestException("Informe sua cidade no perfil antes de criar um jogo");
        }
        if (!request.getEndsAt().isAfter(request.getStartsAt())) {
            throw new BadRequestException("endsAt must be after startsAt");
        }
        Instant now = clock.instant();
        if (!request.getStartsAt().isAfter(now)) {
            throw new BadRequestException("O jogo precisa começar no futuro");
        }
        if (request.getStartsAt().isAfter(now.plus(MAX_ADVANCE))) {
            throw new BadRequestException("Publique jogos com no máximo " + MAX_ADVANCE.toDays() + " dias de antecedência");
        }
        if (Duration.between(request.getStartsAt(), request.getEndsAt()).compareTo(MAX_DURATION) > 0) {
            throw new BadRequestException("O jogo pode durar no máximo " + MAX_DURATION.toHours() + " horas");
        }
        String place = request.getPlace().trim();
        if (place.isEmpty()) {
            throw new BadRequestException("Informe o lugar do jogo");
        }
        int capacity = request.getCapacity() != null ? request.getCapacity() : 4;
        int category = request.getCategory();

        PlayerGroup group = null;
        if (request.getGroupId() != null) {
            group = groupService.requireGroup(request.getGroupId());
            if (!groupService.isMember(group, organizer)) {
                throw new ForbiddenException("Entre no grupo antes de publicar um jogo nele");
            }
        }

        requireRoomForAnotherGame(organizer, now);

        OpenGame game = OpenGame.create(
                organizer,
                clubRepository.findRegisteredByName(place).orElse(null),
                place,
                request.getStartsAt(),
                request.getEndsAt(),
                category,
                capacity,
                group
        );
        openGameRepository.persist(game);

        List<Long> audience = group != null
                ? groupService.memberUserIds(group)
                : userRepository.findByCategoryAndCity(category, organizer.getCity().getId()).stream()
                        .map(User::getId)
                        .toList();
        expoPushService.notifyUsers(
                audience.stream().filter(id -> !Objects.equals(id, organizer.getId())).toList(),
                "Jogo aberto",
                newGameText(game),
                expoPushService.gameData(game.getId())
        );

        return toResponse(game);
    }

    /** Jogo cancelado também conta no limite do dia: cada publicação avisa todo mundo de novo. */
    private void requireRoomForAnotherGame(User organizer, Instant now) {
        userRepository.lock(organizer);
        if (openGameRepository.countUpcomingUnconfirmed(organizer, now) >= MAX_UPCOMING_GAMES) {
            throw new BusinessRuleException("Você já tem " + MAX_UPCOMING_GAMES
                    + " jogos abertos. Confirme ou cancele um deles antes de publicar outro.");
        }
        if (openGameRepository.countCreatedSince(organizer, now.minus(Duration.ofDays(1))) >= MAX_GAMES_PER_DAY) {
            throw new BusinessRuleException("Você já publicou " + MAX_GAMES_PER_DAY
                    + " jogos nas últimas 24 horas. Tente de novo mais tarde.");
        }
    }

    /**
     * Texto do push para quem ainda não está no jogo. Vai para muita gente, então não leva nada digitado por
     * usuários (lugar, nomes, grupo): só os dados do jogo e o nome do clube, se for um clube cadastrado.
     */
    private String newGameText(OpenGame game) {
        String where = game.atRegisteredClub() ? game.getClub().getName() : game.getCity().getName();
        return "%s%dª categoria · %s · %s".formatted(
                game.isGroupScoped() ? "No seu grupo · " : "", game.getCategory(), where, when(game));
    }

    public List<OpenGameResponse> listOpenVisibleTo(User user, int page, int size) {
        if (user.getCategory() == null) {
            throw new BadRequestException("Complete seu perfil com a categoria");
        }
        if (user.getCity() == null) {
            throw new BadRequestException("Informe sua cidade no perfil");
        }
        return toResponses(openGameRepository.findOpenVisibleTo(
                user, user.getCategory(), user.getCity().getId(), clock.instant(), page, size));
    }

    public List<OpenGameResponse> listMine(User user, int page, int size) {
        return toResponses(openGameRepository.findForUser(user, page, size));
    }

    public OpenGameResponse get(User user, Long id) {
        OpenGame game = requireGame(id);
        requireVisible(game, user);
        return toResponseFor(user, game);
    }

    /**
     * Quem pode ver o jogo: o organizador, quem está nele e, até ele terminar, o público a que se destina (o grupo
     * ou a categoria na cidade), que foi avisado por push. Completo, confirmado ou cancelado, o link continua abrindo,
     * mas sem os nomes de quem joga (ver {@link #toResponseFor}).
     */
    private void requireVisible(OpenGame game, User user) {
        if (Objects.equals(game.getOrganizer().getId(), user.getId())
                || gameInterestRepository.findByGameAndUser(game, user).filter(i -> i.getStatus().isIn()).isPresent()
                || game.getEndsAt().isAfter(clock.instant()) && isInAudience(game, user)) {
            return;
        }
        throw new NotFoundException("Game not found");
    }

    private boolean isInAudience(OpenGame game, User user) {
        return game.isGroupScoped()
                ? groupService.isMember(game.getGroup(), user)
                : Objects.equals(user.getCategory(), game.getCategory()) && isInCityOf(game, user);
    }

    private static boolean isInCityOf(OpenGame game, User user) {
        return user.getCity() != null
                && game.getCity() != null
                && Objects.equals(user.getCity().getId(), game.getCity().getId());
    }

    /** Entrar num jogo com vaga. Repetir o pedido de quem já está dentro não muda nada nem avisa de novo. */
    @Transactional
    public OpenGameResponse expressInterest(User user, Long gameId) {
        OpenGame game = requireGameForUpdate(gameId);
        if (game.getStatus() != OpenGameStatus.OPEN && game.getStatus() != OpenGameStatus.FULL) {
            throw new BadRequestException("Este jogo não está aberto para interesse");
        }
        requireNotStarted(game);
        if (Objects.equals(game.getOrganizer().getId(), user.getId())) {
            throw new BadRequestException("Organizador já está no jogo");
        }
        if (game.isGroupScoped()) {
            if (!groupService.isMember(game.getGroup(), user)) {
                throw new ForbiddenException("Só membros do grupo podem aceitar este jogo");
            }
        } else {
            if (user.getCategory() == null || user.getCategory() != game.getCategory()) {
                throw new BadRequestException("Categoria incompatível com o jogo");
            }
            if (!isInCityOf(game, user)) {
                throw new BadRequestException("Só jogadores da mesma cidade podem aceitar este jogo");
            }
        }
        GameInterest existing = gameInterestRepository.findByGameAndUser(game, user).orElse(null);
        if (existing != null && existing.getStatus() == GameInterestStatus.REMOVED) {
            throw new BusinessRuleException("O organizador retirou você deste jogo");
        }
        if (existing != null && existing.getStatus().isIn()) {
            return toResponse(game);
        }
        if (gameInterestRepository.countInterested(game) >= game.seatsNeeded()) {
            throw new BadRequestException("Jogo já está completo");
        }
        userRepository.lock(user);
        if (gameInterestRepository.countUpcomingOf(user, clock.instant()) >= MAX_UPCOMING_INTERESTS) {
            throw new BusinessRuleException("Você já está em " + MAX_UPCOMING_INTERESTS
                    + " jogos que ainda vão acontecer. Saia de um deles antes de entrar em outro.");
        }
        GameInterest interest = existing != null ? existing : GameInterest.create(game, user);
        interest.setStatus(GameInterestStatus.INTERESTED);
        gameInterestRepository.persist(interest);

        boolean notifyOrganizer = takeOrganizerPush(interest);
        refreshFullStatus(game, notifyOrganizer);
        if (notifyOrganizer) {
            expoPushService.notifyUser(
                    game.getOrganizer().getId(),
                    "Interesse no seu jogo",
                    forPush(user.getName()) + " quer jogar",
                    expoPushService.gameData(game.getId())
            );
        }

        return toResponse(game);
    }

    /**
     * Recusar um jogo, ou desistir dele depois de ter entrado. Quem desiste avisa o organizador e libera a vaga: o
     * jogo completo, ou o confirmado que perde um confirmado, volta a aberto. A recusa de quem não estava dentro não
     * mexe no jogo.
     */
    @Transactional
    public OpenGameResponse decline(User user, Long gameId) {
        OpenGame game = requireGameForUpdate(gameId);
        requireVisible(game, user);
        if (Objects.equals(game.getOrganizer().getId(), user.getId())) {
            throw new BusinessRuleException("O organizador não sai do próprio jogo: cancele o jogo");
        }
        if (game.getStatus() == OpenGameStatus.CANCELLED) {
            throw new BusinessRuleException("Este jogo foi cancelado");
        }
        requireNotStarted(game);
        GameInterest interest = gameInterestRepository.findByGameAndUser(game, user)
                .orElseGet(() -> {
                    GameInterest created = GameInterest.create(game, user);
                    created.setStatus(GameInterestStatus.DECLINED);
                    gameInterestRepository.persist(created);
                    return created;
                });
        if (!interest.getStatus().isIn()) {
            return toResponseFor(user, game);
        }
        releaseSeat(game, interest, GameInterestStatus.DECLINED);
        if (takeOrganizerPush(interest)) {
            expoPushService.notifyUser(
                    game.getOrganizer().getId(),
                    "Saiu do seu jogo",
                    forPush(user.getName()) + " não vai mais jogar",
                    expoPushService.gameData(game.getId())
            );
        }
        return toResponseFor(user, game);
    }

    /**
     * O organizador retira um interessado ou confirmado antes do horário. A vaga reabre como numa desistência, e a
     * pessoa é avisada e não consegue voltar a este jogo.
     */
    @Transactional
    public OpenGameResponse removePlayer(User organizer, Long gameId, Long playerId) {
        OpenGame game = requireGameForUpdate(gameId);
        if (!Objects.equals(game.getOrganizer().getId(), organizer.getId())) {
            throw new ForbiddenException("Só o organizador pode retirar um jogador");
        }
        if (game.getStatus() == OpenGameStatus.CANCELLED) {
            throw new BusinessRuleException("Este jogo foi cancelado");
        }
        requireNotStarted(game);
        GameInterest interest = gameInterestRepository.findByGame(game).stream()
                .filter(i -> i.getStatus().isIn() && Objects.equals(i.getUser().getId(), playerId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Este jogador não está no jogo"));
        releaseSeat(game, interest, GameInterestStatus.REMOVED);
        // Sem gameId: quem saiu do jogo pode não conseguir mais abri-lo.
        expoPushService.notifyUser(
                playerId,
                "Você saiu do jogo",
                "O organizador retirou você do jogo de " + when(game),
                Map.of("type", "open_game")
        );
        return toResponse(game);
    }

    /** O jogo completo, ou o confirmado que perde um confirmado, volta a aberto. */
    private void releaseSeat(OpenGame game, GameInterest interest, GameInterestStatus after) {
        boolean lostSeat = game.getStatus() == OpenGameStatus.FULL
                || game.getStatus() == OpenGameStatus.CONFIRMED && interest.getStatus() == GameInterestStatus.CONFIRMED;
        interest.setStatus(after);
        if (lostSeat && gameInterestRepository.countInterested(game) < game.seatsNeeded()) {
            game.setStatus(OpenGameStatus.OPEN);
        }
    }

    /** Se o organizador ainda pode ser avisado do vaivém deste jogador; cada aviso conta. */
    private static boolean takeOrganizerPush(GameInterest interest) {
        if (interest.getOrganizerPushes() >= MAX_ORGANIZER_PUSHES) {
            return false;
        }
        interest.setOrganizerPushes(interest.getOrganizerPushes() + 1);
        return true;
    }

    /**
     * O organizador fecha o time: os confirmados antes de uma desistência continuam, e os interessados mais antigos
     * ocupam as vagas que faltam. O push vai para o time inteiro, que pode ter mudado.
     */
    @Transactional
    public OpenGameResponse confirm(User organizer, Long gameId) {
        OpenGame game = requireGameForUpdate(gameId);
        if (!Objects.equals(game.getOrganizer().getId(), organizer.getId())) {
            throw new ForbiddenException("Só o organizador pode confirmar");
        }
        if (game.getStatus() == OpenGameStatus.CANCELLED) {
            throw new BusinessRuleException("Este jogo foi cancelado");
        }
        if (game.getStatus() == OpenGameStatus.CONFIRMED) {
            throw new BusinessRuleException("Este jogo já foi confirmado");
        }
        requireNotStarted(game);
        List<GameInterest> interested = gameInterestRepository.findInterestedOrdered(game);
        long confirmed = gameInterestRepository.countInterested(game) - interested.size();
        int needed = game.seatsNeeded();
        if (confirmed + interested.size() < needed) {
            throw new BadRequestException(
                    "Ainda faltam jogadores (" + (confirmed + interested.size()) + "/" + needed + ")"
            );
        }
        long seatsLeft = needed - confirmed;
        for (int i = 0; i < interested.size(); i++) {
            interested.get(i).setStatus(i < seatsLeft ? GameInterestStatus.CONFIRMED : GameInterestStatus.DECLINED);
        }
        game.setStatus(OpenGameStatus.CONFIRMED);

        List<Long> playerIds = gameInterestRepository.findByGame(game).stream()
                .filter(i -> i.getStatus() == GameInterestStatus.CONFIRMED)
                .map(i -> i.getUser().getId())
                .collect(Collectors.toList());
        expoPushService.notifyUsers(
                playerIds,
                "Jogo confirmado",
                forPush(game.placeName()) + " · time fechado",
                expoPushService.gameData(game.getId())
        );

        return toResponse(game);
    }

    /**
     * O organizador cancela o jogo antes do horário: ele sai da lista de abertos e quem estava interessado ou
     * confirmado recebe um push. O jogo continua existindo, para o link e o push abrirem "Cancelado".
     */
    @Transactional
    public OpenGameResponse cancel(User organizer, Long gameId) {
        OpenGame game = requireGameForUpdate(gameId);
        if (!Objects.equals(game.getOrganizer().getId(), organizer.getId())) {
            throw new ForbiddenException("Só o organizador pode cancelar o jogo");
        }
        if (game.getStatus() == OpenGameStatus.CANCELLED) {
            throw new BusinessRuleException("Este jogo já foi cancelado");
        }
        requireNotStarted(game);
        game.setStatus(OpenGameStatus.CANCELLED);

        List<Long> playerIds = gameInterestRepository.findByGame(game).stream()
                .filter(i -> i.getStatus().isIn())
                .map(i -> i.getUser().getId())
                .toList();
        expoPushService.notifyUsers(
                playerIds,
                "Jogo cancelado",
                String.format("%s cancelou o jogo de %s no %s", forPush(organizer.getName()), when(game),
                        forPush(game.placeName())),
                expoPushService.gameData(game.getId())
        );

        return toResponse(game);
    }

    public List<PlayerResponse> listAvailablePlayers(int category, Long cityId, Long excludeUserId) {
        return userRepository.findAvailableTodayByCategoryAndCity(category, cityId).stream()
                .filter(u -> !Objects.equals(u.getId(), excludeUserId))
                .map(PlayerResponse::from)
                .toList();
    }

    private void refreshFullStatus(OpenGame game, boolean notifyOrganizer) {
        long interested = gameInterestRepository.countInterested(game);
        if (interested >= game.seatsNeeded()) {
            game.setStatus(OpenGameStatus.FULL);
            if (notifyOrganizer) {
                expoPushService.notifyUser(
                        game.getOrganizer().getId(),
                        "Time completo",
                        interested + " atletas interessados — confirme o jogo",
                        expoPushService.gameData(game.getId())
                );
            }
        }
    }

    private void requireNotStarted(OpenGame game) {
        if (!game.getStartsAt().isAfter(clock.instant())) {
            throw new BusinessRuleException("O jogo já começou");
        }
    }

    private OpenGame requireGame(Long id) {
        return openGameRepository.findActiveById(id)
                .orElseThrow(() -> new NotFoundException("Game not found"));
    }

    private OpenGame requireGameForUpdate(Long id) {
        return openGameRepository.findActiveByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("Game not found"));
    }

    private String when(OpenGame game) {
        return DAY_AND_TIME.format(game.getStartsAt().atZone(clock.getZone()));
    }

    /** Nome ou lugar digitado, em uma linha e curto, para o push de quem já está no jogo. */
    private static String forPush(String text) {
        String line = text.replaceAll("[\\p{C}\\p{Z}\\s]+", " ").trim();
        if (line.codePointCount(0, line.length()) <= MAX_TEXT_IN_PUSH) {
            return line;
        }
        return line.substring(0, line.offsetByCodePoints(0, MAX_TEXT_IN_PUSH - 1)).trim() + "…";
    }

    private OpenGameResponse toResponse(OpenGame game) {
        return OpenGameResponse.from(game, gameInterestRepository.findByGame(game));
    }

    /**
     * O jogo como esta pessoa o vê: quem está de fora só vê os nomes dos jogadores enquanto o jogo está na lista de
     * abertos; depois disso, só quantos são.
     */
    private OpenGameResponse toResponseFor(User user, OpenGame game) {
        List<GameInterest> interests = gameInterestRepository.findByGame(game);
        OpenGameResponse response = OpenGameResponse.from(game, interests);
        boolean listed = game.getStatus() == OpenGameStatus.OPEN && game.getStartsAt().isAfter(clock.instant());
        boolean takesPart = Objects.equals(game.getOrganizer().getId(), user.getId()) || interests.stream()
                .anyMatch(i -> i.getStatus().isIn() && Objects.equals(i.getUser().getId(), user.getId()));
        if (!listed && !takesPart) {
            response.setInterests(List.of());
        }
        return response;
    }

    private List<OpenGameResponse> toResponses(List<OpenGame> games) {
        Map<Long, List<GameInterest>> interests = gameInterestRepository.findByGames(games).stream()
                .collect(Collectors.groupingBy(i -> i.getGame().getId()));
        return games.stream()
                .map(game -> OpenGameResponse.from(game, interests.getOrDefault(game.getId(), List.of())))
                .toList();
    }
}
