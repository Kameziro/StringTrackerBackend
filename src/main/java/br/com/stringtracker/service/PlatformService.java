package br.com.stringtracker.service;

import br.com.stringtracker.dto.ClubAdminsResponse;
import br.com.stringtracker.dto.CreateClubRequest;
import br.com.stringtracker.dto.InviteResponse;
import br.com.stringtracker.dto.PlatformClubResponse;
import br.com.stringtracker.model.City;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubAdmin;
import br.com.stringtracker.model.Invite;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.repository.CityRepository;
import br.com.stringtracker.repository.ClubAdminRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.InviteRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;

import java.util.List;

/** Área da plataforma: cadastra clubes, convida o primeiro admin e remove admins. Só para admin da plataforma. */
@ApplicationScoped
public class PlatformService {

    @Inject
    ClubAccessService access;

    @Inject
    ClubRepository clubRepository;

    @Inject
    CityRepository cityRepository;

    @Inject
    ClubAdminRepository clubAdminRepository;

    @Inject
    InviteRepository inviteRepository;

    @Inject
    InviteService inviteService;

    @Inject
    ClubAdminService clubAdminService;

    @Transactional
    public List<PlatformClubResponse> listClubs() {
        access.requirePlatformAdmin();
        return clubRepository.listAllActive().stream().map(PlatformClubResponse::from).toList();
    }

    @Transactional
    public PlatformClubResponse createClub(CreateClubRequest request) {
        access.requirePlatformAdmin();
        String name = request.name().trim();
        City city = cityRepository.findByIdOptional(request.cityId())
                .orElseThrow(() -> new BadRequestException("Cidade não encontrada"));
        if (clubRepository.findByNameIgnoreCase(name).isPresent()) {
            throw new BadRequestException("Já existe um clube com esse nome");
        }
        Club club = Club.create(name);
        club.setCity(city);
        clubRepository.persist(club);
        return PlatformClubResponse.from(club);
    }

    public InviteResponse inviteAdmin(long clubId, String email) {
        access.requirePlatformAdmin();
        return inviteService.inviteClubAdmin(clubId, email);
    }

    @Transactional
    public ClubAdminsResponse listAdmins(long clubId) {
        access.requirePlatformAdmin();
        requireClub(clubId);
        return clubAdminService.adminsOf(clubId);
    }

    /** Tira o admin do clube e invalida os convites de admin pendentes dele. O clube nunca fica sem admin. */
    @Transactional
    public void removeAdmin(long clubId, long userId) {
        access.requirePlatformAdmin();
        // Sem o lock, duas remoções simultâneas contariam uma a outra e deixariam o clube sem admin.
        inviteRepository.lockInvitesOfClub(clubId);
        ClubAdmin admin = clubAdminRepository.findLink(clubId, userId)
                .filter(ClubAdmin::isActive)
                .orElseThrow(() -> new NotFoundException("Administrador não encontrado neste clube"));
        if (!clubAdminRepository.existsOtherAdmin(clubId, userId)) {
            throw new BusinessRuleException("Este é o único administrador do clube. Adicione outro antes de removê-lo");
        }
        admin.markExcluded();
        inviteRepository.findPending(clubId, admin.getUser().getEmail(), InviteKind.CLUB_ADMIN)
                .forEach(Invite::markExcluded);
    }

    @Transactional
    public void cancelInvite(long clubId, long inviteId) {
        access.requirePlatformAdmin();
        inviteService.cancel(clubId, inviteId);
    }

    private Club requireClub(long clubId) {
        return clubRepository.findActiveById(clubId)
                .orElseThrow(() -> new NotFoundException("Clube não encontrado"));
    }
}
