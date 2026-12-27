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
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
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

    @Transactional
    public ProfileResponse uploadAvatar(User user, FileUpload file) {
        if (file == null || file.size() <= 0) {
            throw new BadRequestException("Envie um arquivo de imagem no campo file");
        }
        User managed = userRepository.findByIdOptional(user.getId())
                .orElseThrow(() -> new NotFoundException("User not found"));

        String previousUrl = managed.getAvatarUrl();
        String previousKey = objectStorage.extractObjectKey(previousUrl);
        String contentType = file.contentType();
        try (InputStream in = Files.newInputStream(file.uploadedFile())) {
            String publicUrl = objectStorage.uploadUserAvatar(
                    managed.getId(),
                    in,
                    file.size(),
                    contentType
            );
            managed.setAvatarUrl(publicUrl);
        } catch (IOException e) {
            throw new BadRequestException("Não foi possível ler a imagem enviada");
        }

        String newKey = objectStorage.extractObjectKey(managed.getAvatarUrl());
        // mesmo object key = sobrescrito no armazenamento — não apagar o arquivo novo
        if (previousKey != null && newKey != null && !previousKey.equals(newKey)) {
            objectStorage.deleteObjectIfPresent(previousUrl);
        }
        return ProfileResponse.from(managed, objectStorage);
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
        deviceTokenRepository.findByToken(request.getExpoPushToken().trim())
                .filter(token -> Objects.equals(token.getUser().getId(), user.getId()))
                .ifPresent(DeviceToken::markExcluded);
    }
}
