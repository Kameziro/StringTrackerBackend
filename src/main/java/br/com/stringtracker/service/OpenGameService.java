package br.com.stringtracker.service;

import br.com.stringtracker.dto.CreateOpenGameRequest;
import br.com.stringtracker.dto.OpenGameResponse;
import br.com.stringtracker.dto.PlayerResponse;
import br.com.stringtracker.model.Club;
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
import java.time.format.DateTimeFormatter;
import java.util.List;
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
        String place = request.getPlace().trim();
        if (place.isEmpty()) {
            throw new BadRequestException("Informe o lugar do jogo");
        }
        Club club = clubRepository.findOrCreateByName(place);
        int capacity = request.getCapacity() != null ? request.getCapacity() : 4;
        int category = request.getCategory();

        PlayerGroup group = null;
        if (request.getGroupId() != null) {
            group = groupService.requireGroup(request.getGroupId());
            if (!groupService.isMember(group, organizer)) {
                throw new ForbiddenException("Entre no grupo antes de publicar um jogo nele");
            }
        }

        OpenGame game = OpenGame.create(
                organizer,
                club,
                request.getStartsAt(),
                request.getEndsAt(),
                category,
                capacity,
                group
        );
        openGameRepository.persist(game);

        List<Long> notifyIds;
        String pushBody;
        if (group != null) {
            notifyIds = groupService.memberUserIds(group).stream()
                    .filter(id -> !Objects.equals(id, organizer.getId()))
                    .toList();
            pushBody = String.format("%s · %s · grupo %s", club.getName(), organizer.getName(), group.getName());
        } else {
            notifyIds = userRepository.findByCategoryAndCity(category, organizer.getCity().getId()).stream()
                    .map(User::getId)
                    .filter(id -> !Objects.equals(id, organizer.getId()))
                    .toList();
            pushBody = String.format("%s · %s · %dª categoria", club.getName(), organizer.getName(), category);
        }
        expoPushService.notifyUsers(
                notifyIds,
                "Jogo aberto",
                pushBody,
                expoPushService.gameData(game.getId())
        );

        return toResponse(game);
    }

    public List<OpenGameResponse> listOpenVisibleTo(User user) {
        if (user.getCategory() == null) {
            throw new BadRequestException("Complete seu perfil com a categoria");
        }
        if (user.getCity() == null) {
            throw new BadRequestException("Informe sua cidade no perfil");
        }
        return openGameRepository.findOpenVisibleTo(user, user.getCategory(), user.getCity().getId(), clock.instant()).stream()
                .map(this::toResponse)
                .toList();
    }

    public List<OpenGameResponse> listMine(User user) {
        return openGameRepository.findForUser(user).stream()
                .map(this::toResponse)
                .toList();
    }

    public OpenGameResponse get(Long id) {
        return toResponse(requireGame(id));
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
            if (user.getCity() == null
                    || game.getOrganizer().getCity() == null
                    || !Objects.equals(user.getCity().getId(), game.getOrganizer().getCity().getId())) {
                throw new BadRequestException("Só jogadores da mesma cidade podem aceitar este jogo");
            }
        }
        GameInterest existing = gameInterestRepository.findByGameAndUser(game, user).orElse(null);
        if (existing != null && existing.getStatus() != GameInterestStatus.DECLINED) {
            return toResponse(game);
        }
        if (gameInterestRepository.countInterested(game) >= game.seatsNeeded()) {
            throw new BadRequestException("Jogo já está completo");
        }
        if (existing != null) {
            existing.setStatus(GameInterestStatus.INTERESTED);
        } else {
            gameInterestRepository.persist(GameInterest.create(game, user));
        }

        refreshFullStatus(game);

        expoPushService.notifyUser(
                game.getOrganizer().getId(),
                "Interesse no seu jogo",
                user.getName() + " quer jogar",
                expoPushService.gameData(game.getId())
        );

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
        GameInterestStatus before = interest.getStatus();
        interest.setStatus(GameInterestStatus.DECLINED);
        boolean wasIn = before == GameInterestStatus.INTERESTED || before == GameInterestStatus.CONFIRMED;
        boolean lostSeat = game.getStatus() == OpenGameStatus.FULL && wasIn
                || game.getStatus() == OpenGameStatus.CONFIRMED && before == GameInterestStatus.CONFIRMED;
        if (lostSeat && gameInterestRepository.countInterested(game) < game.seatsNeeded()) {
            game.setStatus(OpenGameStatus.OPEN);
        }
        if (wasIn) {
            expoPushService.notifyUser(
                    game.getOrganizer().getId(),
                    "Saiu do seu jogo",
                    user.getName() + " não vai mais jogar",
                    expoPushService.gameData(game.getId())
            );
        }
        return toResponse(game);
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
                game.getClub().getName() + " · time fechado",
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
                .filter(i -> i.getStatus() == GameInterestStatus.INTERESTED || i.getStatus() == GameInterestStatus.CONFIRMED)
                .map(i -> i.getUser().getId())
                .toList();
        expoPushService.notifyUsers(
                playerIds,
                "Jogo cancelado",
                String.format("%s cancelou o jogo de %s no %s", organizer.getName(),
                        DAY_AND_TIME.format(game.getStartsAt().atZone(clock.getZone())), game.getClub().getName()),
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

    private void refreshFullStatus(OpenGame game) {
        long interested = gameInterestRepository.countInterested(game);
        if (interested >= game.seatsNeeded()) {
            game.setStatus(OpenGameStatus.FULL);
            expoPushService.notifyUser(
                    game.getOrganizer().getId(),
                    "Time completo",
                    interested + " atletas interessados — confirme o jogo",
                    expoPushService.gameData(game.getId())
            );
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

    private OpenGameResponse toResponse(OpenGame game) {
        return OpenGameResponse.from(game, gameInterestRepository.findByGame(game));
    }
}
