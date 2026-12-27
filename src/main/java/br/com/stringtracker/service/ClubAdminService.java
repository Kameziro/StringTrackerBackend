package br.com.stringtracker.service;

import br.com.stringtracker.dto.ClubAdminsResponse;
import br.com.stringtracker.dto.ClubPhotoResponse;
import br.com.stringtracker.dto.ClubProfileResponse;
import br.com.stringtracker.dto.InviteResponse;
import br.com.stringtracker.dto.PendingInviteResponse;
import br.com.stringtracker.dto.UpdateClubProfileRequest;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.ClubPhoto;
import br.com.stringtracker.model.InviteKind;
import br.com.stringtracker.repository.ClubAdminRepository;
import br.com.stringtracker.repository.ClubPhotoRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.InviteRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/** Perfil, imagens e convites do clube. Todo método exige ser admin do clube pedido. */
@ApplicationScoped
public class ClubAdminService {

    private static final int MAX_PHOTOS = 10;

    @Inject
    ClubAccessService access;

    @Inject
    ClubRepository clubRepository;

    @Inject
    ClubPhotoRepository photoRepository;

    @Inject
    ClubAdminRepository adminRepository;

    @Inject
    InviteRepository inviteRepository;

    @Inject
    InviteService inviteService;

    @Inject
    Clock clock;

    @Inject
    ObjectStorage storage;

    @Inject
    ImageUploadService imageUploads;

    @Inject
    CurrentUserService currentUser;

    @Transactional
    public ClubProfileResponse getProfile(long clubId) {
        access.requireClubAdmin(clubId);
        return toProfile(requireClub(clubId));
    }

    @Transactional
    public ClubProfileResponse updateProfile(long clubId, UpdateClubProfileRequest request) {
        access.requireClubAdmin(clubId);
        Club club = requireClub(clubId);
        String name = request.name().trim();
        clubRepository.findByNameIgnoreCase(name)
                .filter(other -> !other.getId().equals(clubId))
                .ifPresent(other -> {
                    throw new BadRequestException("Já existe um clube com esse nome");
                });
        club.setName(name);
        club.setAddress(blankToNull(request.address()));
        club.setWhatsapp(normalizeWhatsapp(request.whatsapp()));
        return toProfile(club);
    }

    public ClubProfileResponse uploadLogo(long clubId, FileUpload file) {
        return imageUploads.upload(file,
                () -> {
                    access.requireClubAdmin(clubId);
                    requireClub(clubId);
                    return currentUser.requireCurrentUser().getId();
                },
                (data, size) -> storage.uploadClubImage(clubId, ObjectStorage.ClubImageKind.LOGO, data, size),
                url -> {
                    Club club = lockClub(clubId);
                    access.requireClubAdmin(clubId);
                    String previousUrl = club.getLogoUrl();
                    club.setLogoUrl(url);
                    return new ImageUploadService.Saved<>(toProfile(club), previousUrl);
                });
    }

    public ClubPhotoResponse addPhoto(long clubId, FileUpload file) {
        return imageUploads.upload(file,
                () -> {
                    access.requireClubAdmin(clubId);
                    requireClub(clubId);
                    requireRoomForPhoto(photoRepository.listByClub(clubId));
                    return currentUser.requireCurrentUser().getId();
                },
                (data, size) -> storage.uploadClubImage(clubId, ObjectStorage.ClubImageKind.PHOTO, data, size),
                url -> {
                    // O clube travado põe em fila os envios simultâneos: o limite vale na hora de gravar.
                    Club club = lockClub(clubId);
                    access.requireClubAdmin(clubId);
                    List<ClubPhoto> photos = photoRepository.listByClub(clubId);
                    requireRoomForPhoto(photos);
                    int position = photos.isEmpty() ? 0 : photos.get(photos.size() - 1).getPosition() + 1;
                    ClubPhoto photo = ClubPhoto.create(club, url, position);
                    photoRepository.persist(photo);
                    return new ImageUploadService.Saved<>(ClubPhotoResponse.from(photo, storage), null);
                });
    }

    public void removePhoto(long clubId, long photoId) {
        String url = QuarkusTransaction.requiringNew().call(() -> {
            access.requireClubAdmin(clubId);
            // Travada para apagar o objeto certo se o LegacyPhotoJob estiver trocando a URL.
            ClubPhoto photo = photoRepository.find("id = ?1 and club.id = ?2 and active = true", photoId, clubId)
                    .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional()
                    .orElseThrow(() -> new NotFoundException("Foto não encontrada"));
            photo.markExcluded();
            return photo.getUrl();
        });
        storage.deleteObjectIfPresent(url);
    }

    @Transactional
    public ClubAdminsResponse listAdmins(long clubId) {
        access.requireClubAdmin(clubId);
        return adminsOf(clubId);
    }

    /** Quem chama já conferiu o acesso (admin do clube ou da plataforma). */
    ClubAdminsResponse adminsOf(long clubId) {
        Instant now = clock.instant();
        return new ClubAdminsResponse(
                adminRepository.listActiveOfClub(clubId).stream().map(ClubAdminsResponse.Admin::from).toList(),
                inviteRepository.listPendingOfClub(clubId, InviteKind.CLUB_ADMIN).stream()
                        .map(invite -> PendingInviteResponse.from(invite, now)).toList());
    }

    public InviteResponse inviteAdmin(long clubId, String email) {
        access.requireClubAdmin(clubId);
        return inviteService.inviteClubAdmin(clubId, email);
    }

    public InviteResponse inviteCoach(long clubId, String email) {
        access.requireClubAdmin(clubId);
        return inviteService.inviteCoach(clubId, email);
    }

    /** Cancela um convite pendente do clube, de admin ou de professor. */
    @Transactional
    public void cancelInvite(long clubId, long inviteId) {
        access.requireClubAdmin(clubId);
        inviteService.cancel(clubId, inviteId);
    }

    private Club requireClub(long clubId) {
        return clubRepository.findActiveById(clubId)
                .orElseThrow(() -> new NotFoundException("Clube não encontrado"));
    }

    private Club lockClub(long clubId) {
        return clubRepository.find("id = ?1 and active = true", clubId)
                .withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional()
                .orElseThrow(() -> new NotFoundException("Clube não encontrado"));
    }

    private static void requireRoomForPhoto(List<ClubPhoto> photos) {
        if (photos.size() >= MAX_PHOTOS) {
            throw new BusinessRuleException("Limite de 10 fotos atingido");
        }
    }

    private ClubProfileResponse toProfile(Club club) {
        return ClubProfileResponse.from(club, photoRepository.listByClub(club.getId()), storage);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String normalizeWhatsapp(String raw) {
        return raw == null || raw.isBlank() ? null : PhoneNumber.digitsOf(raw, "WhatsApp inválido");
    }
}
