package br.com.stringtracker.service;

import br.com.stringtracker.dto.CreateGroupRequest;
import br.com.stringtracker.dto.GroupDetailResponse;
import br.com.stringtracker.dto.GroupResponse;
import br.com.stringtracker.dto.UpdateGroupMemberRoleRequest;
import br.com.stringtracker.model.GroupMember;
import br.com.stringtracker.model.GroupRole;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import br.com.stringtracker.repository.GroupMemberRepository;
import br.com.stringtracker.repository.PlayerGroupRepository;
import br.com.stringtracker.repository.UserRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotFoundException;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class GroupService {

    private static final int MAX_GROUPS_PER_USER = 10;

    @Inject
    PlayerGroupRepository playerGroupRepository;

    @Inject
    GroupMemberRepository groupMemberRepository;

    @Inject
    UserRepository userRepository;

    @Inject
    ObjectStorage objectStorage;

    @Inject
    AfterCommitExecutor afterCommit;

    public List<GroupResponse> listAll(User user, int page, int size) {
        return toResponses(playerGroupRepository.listOrdered(page, size), user);
    }

    public List<GroupResponse> listMine(User user, int page, int size) {
        return toResponses(groupMemberRepository.findByUser(user, page, size).stream()
                .map(GroupMember::getGroup)
                .toList(), user);
    }

    public GroupDetailResponse getDetail(User user, Long groupId) {
        PlayerGroup group = requireGroup(groupId);
        GroupMember me = groupMemberRepository.findByGroupAndUser(group, user).orElse(null);
        List<GroupMember> members = groupMemberRepository.findByGroup(group).stream()
                .sorted(roleThenName())
                .toList();
        return GroupDetailResponse.from(
                group,
                me != null,
                me != null ? me.getRole() : null,
                members,
                objectStorage
        );
    }

    @Transactional
    public GroupResponse create(User user, CreateGroupRequest request) {
        String name = request.getName().trim();
        if (playerGroupRepository.findByNameIgnoreCase(name).isPresent()) {
            throw new BadRequestException("Já existe um grupo com esse nome");
        }
        userRepository.lock(user);
        if (playerGroupRepository.countCreatedBy(user) >= MAX_GROUPS_PER_USER) {
            throw new BusinessRuleException("Você já criou " + MAX_GROUPS_PER_USER
                    + " grupos. Exclua um deles antes de criar outro.");
        }
        PlayerGroup group = PlayerGroup.create(name, user);
        playerGroupRepository.persist(group);
        groupMemberRepository.persist(GroupMember.create(group, user, GroupRole.ADMIN));
        return toResponse(group, user);
    }

    /**
     * O administrador exclui o grupo: ele some das listas, todos saem e as imagens são apagadas. Os jogos já
     * publicados continuam para o organizador e para quem está neles.
     */
    @Transactional
    public void delete(User user, Long groupId) {
        PlayerGroup group = requireGroupForUpdate(groupId);
        if (requireMembership(group, user).getRole() != GroupRole.ADMIN) {
            throw new ForbiddenException("Só administradores podem excluir o grupo");
        }
        String avatarUrl = group.getAvatarUrl();
        String bannerUrl = group.getBannerUrl();
        group.setAvatarUrl(null);
        group.setBannerUrl(null);
        group.markExcluded();
        groupMemberRepository.excludeAllOf(group, Instant.now());
        afterCommit.execute(() -> {
            objectStorage.deleteObjectIfPresent(avatarUrl);
            objectStorage.deleteObjectIfPresent(bannerUrl);
        });
    }

    @Transactional
    public GroupResponse join(User user, Long groupId) {
        PlayerGroup group = requireGroupForUpdate(groupId);
        if (!groupMemberRepository.isMember(group, user)) {
            groupMemberRepository.persist(GroupMember.create(group, user, GroupRole.MEMBER));
        }
        return toResponse(group, user);
    }

    @Transactional
    public GroupResponse leave(User user, Long groupId) {
        PlayerGroup group = requireGroupForUpdate(groupId);
        GroupMember me = groupMemberRepository.findByGroupAndUser(group, user)
                .orElseThrow(() -> new BadRequestException("Você não está neste grupo"));
        if (me.getRole() == GroupRole.ADMIN && groupMemberRepository.countAdmins(group) <= 1) {
            throw new BadRequestException(
                    "Você é o único administrador. Escolha outra pessoa como administrador antes de sair.");
        }
        groupMemberRepository.delete(me);
        return toResponse(group, user);
    }

    @Transactional
    public GroupDetailResponse updateMemberRole(
            User actor,
            Long groupId,
            Long targetUserId,
            UpdateGroupMemberRoleRequest request
    ) {
        PlayerGroup group = requireGroupForUpdate(groupId);
        GroupMember actorMember = requireMembership(group, actor);
        if (actorMember.getRole() != GroupRole.ADMIN) {
            throw new ForbiddenException("Só administradores podem mudar a função de alguém");
        }
        if (request.getRole() == null) {
            throw new BadRequestException("Escolha uma função");
        }

        GroupMember target = groupMemberRepository.findByGroupIdAndUserId(groupId, targetUserId)
                .orElseThrow(() -> new NotFoundException("Membro não encontrado"));

        if (request.getRole() != GroupRole.ADMIN
                && target.getRole() == GroupRole.ADMIN
                && groupMemberRepository.countAdmins(group) <= 1) {
            throw new BadRequestException(
                    "Não dá para tirar a função de administrador: o grupo ficaria sem responsável. "
                            + "Escolha outra pessoa como administrador primeiro.");
        }

        target.setRole(request.getRole());
        return getDetail(actor, groupId);
    }

    @Transactional
    public GroupDetailResponse uploadImage(
            User user,
            Long groupId,
            ObjectStorage.GroupImageKind kind,
            FileUpload file
    ) {
        if (file == null || file.size() <= 0) {
            throw new BadRequestException("Envie um arquivo de imagem no campo file");
        }
        PlayerGroup group = requireGroup(groupId);
        GroupMember me = requireMembership(group, user);
        if (me.getRole() != GroupRole.ADMIN && me.getRole() != GroupRole.MODERATOR) {
            throw new ForbiddenException(
                    "Só administradores ou moderadores podem alterar a imagem do grupo");
        }

        String previousUrl = kind == ObjectStorage.GroupImageKind.AVATAR
                ? group.getAvatarUrl()
                : group.getBannerUrl();
        String previousKey = objectStorage.extractObjectKey(previousUrl);

        try (InputStream in = Files.newInputStream(file.uploadedFile())) {
            String url = objectStorage.uploadGroupImage(
                    group.getId(),
                    kind,
                    in,
                    file.size(),
                    file.contentType()
            );
            if (kind == ObjectStorage.GroupImageKind.AVATAR) {
                group.setAvatarUrl(url);
            } else {
                group.setBannerUrl(url);
            }
        } catch (IOException e) {
            throw new BadRequestException("Não foi possível ler a imagem enviada");
        }

        String newKey = objectStorage.extractObjectKey(
                kind == ObjectStorage.GroupImageKind.AVATAR
                        ? group.getAvatarUrl()
                        : group.getBannerUrl()
        );
        if (previousKey != null && newKey != null && !previousKey.equals(newKey)) {
            objectStorage.deleteObjectIfPresent(previousUrl);
        }

        return getDetail(user, groupId);
    }

    public PlayerGroup requireGroup(Long id) {
        return playerGroupRepository.findActiveById(id)
                .orElseThrow(() -> new NotFoundException("Grupo não encontrado"));
    }

    private PlayerGroup requireGroupForUpdate(Long id) {
        return playerGroupRepository.findActiveByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("Grupo não encontrado"));
    }

    public boolean isMember(PlayerGroup group, User user) {
        return groupMemberRepository.isMember(group, user);
    }

    public List<Long> memberUserIds(PlayerGroup group) {
        return groupMemberRepository.findMemberUserIds(group);
    }

    private GroupMember requireMembership(PlayerGroup group, User user) {
        return groupMemberRepository.findByGroupAndUser(group, user)
                .orElseThrow(() -> new ForbiddenException("Você não é membro deste grupo"));
    }

    private static Comparator<GroupMember> roleThenName() {
        return Comparator
                .comparingInt((GroupMember m) -> roleRank(m.getRole()))
                .thenComparing(m -> m.getUser().getName(), String.CASE_INSENSITIVE_ORDER);
    }

    private static int roleRank(GroupRole role) {
        if (role == null) {
            return 3;
        }
        return switch (role) {
            case ADMIN -> 0;
            case MODERATOR -> 1;
            case MEMBER -> 2;
        };
    }

    private List<GroupResponse> toResponses(List<PlayerGroup> groups, User user) {
        Map<Long, Long> memberCounts = groupMemberRepository.countByGroups(groups);
        Set<Long> joined = groupMemberRepository.findJoinedGroupIds(user, groups);
        return groups.stream()
                .map(group -> GroupResponse.from(
                        group,
                        memberCounts.getOrDefault(group.getId(), 0L),
                        joined.contains(group.getId()),
                        objectStorage
                ))
                .toList();
    }

    private GroupResponse toResponse(PlayerGroup group, User user) {
        return GroupResponse.from(
                group,
                groupMemberRepository.countByGroup(group),
                groupMemberRepository.isMember(group, user),
                objectStorage
        );
    }
}
