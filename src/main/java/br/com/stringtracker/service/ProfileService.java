package br.com.stringtracker.service;

import br.com.stringtracker.dto.AvailabilitySlotResponse;
import br.com.stringtracker.dto.ProfileResponse;
import br.com.stringtracker.dto.RegisterDeviceTokenRequest;
import br.com.stringtracker.dto.RemoveDeviceTokenRequest;
import br.com.stringtracker.dto.UpdateAvailabilityRequest;
import br.com.stringtracker.dto.UpdateProfileRequest;
import br.com.stringtracker.model.AvailabilitySlot;
import br.com.stringtracker.model.City;
import br.com.stringtracker.model.Club;
import br.com.stringtracker.model.DeviceToken;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.AvailabilitySlotRepository;
import br.com.stringtracker.repository.CityRepository;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.repository.DeviceTokenRepository;
import br.com.stringtracker.repository.UserRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@ApplicationScoped
public class ProfileService {

    private static final int MAX_DEVICE_TOKENS = 10;

    @Inject
    UserRepository userRepository;

    @Inject
    AvailabilitySlotRepository availabilitySlotRepository;

    @Inject
    ClubRepository clubRepository;

    @Inject
    CityRepository cityRepository;

    @Inject
    DeviceTokenRepository deviceTokenRepository;

    @Inject
    ObjectStorage objectStorage;

    @Inject
    ImageUploadService imageUploads;

    @Transactional
    public ProfileResponse updateProfile(User user, UpdateProfileRequest request) {
        User managed = userRepository.findByIdOptional(user.getId())
                .orElseThrow(() -> new NotFoundException("User not found"));
        City city = cityRepository.findByIdOptional(request.getCityId())
                .orElseThrow(() -> new NotFoundException("Cidade não encontrada"));
        managed.setName(request.getName().trim());
        managed.setCategory(request.getCategory());
        managed.setCity(city);
        boolean available = Boolean.TRUE.equals(request.getAvailableToday());
        managed.setAvailableToday(available);
        managed.setAvailableTodayAt(available ? Instant.now() : null);
        return ProfileResponse.from(managed, objectStorage);
    }

    public ProfileResponse getProfile(User user) {
        return ProfileResponse.from(user, objectStorage);
    }

    public ProfileResponse uploadAvatar(User user, FileUpload file) {
        long userId = user.getId();
        return imageUploads.upload(file,
                () -> requireActive(userId, LockModeType.NONE).getId(),
                (data, size) -> objectStorage.uploadUserAvatar(userId, data, size),
                url -> {
                    // Com a linha travada, dois envios ao mesmo tempo não deixam uma foto sem dono.
                    User managed = requireActive(userId, LockModeType.PESSIMISTIC_WRITE);
                    String previousUrl = managed.getAvatarUrl();
                    managed.setAvatarUrl(url);
                    return new ImageUploadService.Saved<>(ProfileResponse.from(managed, objectStorage), previousUrl);
                });
    }

    private User requireActive(long userId, LockModeType lock) {
        User user = userRepository.find("id", userId).withLock(lock).firstResultOptional()
                .orElseThrow(() -> new NotFoundException("User not found"));
        if (!user.isActive()) {
            throw new ForbiddenException("Conta desativada");
        }
        return user;
    }

    @Transactional
    public List<AvailabilitySlotResponse> replaceAvailability(User user, UpdateAvailabilityRequest request) {
        User managed = userRepository.findByIdOptional(user.getId())
                .orElseThrow(() -> new NotFoundException("User not found"));
        Set<Long> clubIds = request.getSlots().stream()
                .map(UpdateAvailabilityRequest.AvailabilitySlotRequest::getClubId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, Club> clubs = clubRepository.listActiveByIds(clubIds).stream()
                .collect(Collectors.toMap(Club::getId, Function.identity()));
        if (clubs.size() < clubIds.size()) {
            throw new NotFoundException("Club not found");
        }
        availabilitySlotRepository.deleteByUser(managed);
        for (UpdateAvailabilityRequest.AvailabilitySlotRequest slotReq : request.getSlots()) {
            if (!slotReq.getEndTime().isAfter(slotReq.getStartTime())) {
                throw new BadRequestException("endTime must be after startTime");
            }
            AvailabilitySlot slot = AvailabilitySlot.create(
                    managed,
                    slotReq.getDayOfWeek(),
                    slotReq.getStartTime(),
                    slotReq.getEndTime(),
                    slotReq.getClubId() == null ? null : clubs.get(slotReq.getClubId())
            );
            availabilitySlotRepository.persist(slot);
        }
        return listAvailability(managed);
    }

    public List<AvailabilitySlotResponse> listAvailability(User user) {
        return availabilitySlotRepository.findByUser(user).stream()
                .map(AvailabilitySlotResponse::from)
                .toList();
    }

    @Transactional
    public void registerDeviceToken(User user, RegisterDeviceTokenRequest request) {
        User managed = userRepository.lock(user);
        String token = request.getExpoPushToken().trim();
        DeviceToken existing = deviceTokenRepository.findByToken(token).orElse(null);
        if (existing != null) {
            existing.setUser(managed);
            existing.setPlatform(request.getPlatform().trim());
            existing.setUpdateDate(Instant.now());
        } else {
            deviceTokenRepository.persist(DeviceToken.create(managed, token, request.getPlatform().trim()));
        }
        // O app registra o token a cada abertura: os que passam do limite são os vistos há mais tempo.
        deviceTokenRepository.findByUserNewestFirst(managed).stream()
                .skip(MAX_DEVICE_TOKENS)
                .forEach(DeviceToken::markExcluded);
    }

    /** O aparelho deixa de receber os avisos deste usuário. Token desconhecido ou de outra pessoa não muda nada. */
    @Transactional
    public void removeDeviceToken(User user, RemoveDeviceTokenRequest request) {
        deviceTokenRepository.excludeOf(user, request.getExpoPushToken().trim(), Instant.now());
    }
}
