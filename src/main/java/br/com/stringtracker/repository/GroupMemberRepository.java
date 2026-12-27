package br.com.stringtracker.repository;

import br.com.stringtracker.model.GroupMember;
import br.com.stringtracker.model.GroupRole;
import br.com.stringtracker.model.PlayerGroup;
import br.com.stringtracker.model.User;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@ApplicationScoped
public class GroupMemberRepository implements PanacheRepository<GroupMember> {

    public Optional<GroupMember> findByGroupAndUser(PlayerGroup group, User user) {
        return find("active = true and group = ?1 and user = ?2", group, user).firstResultOptional();
    }

    public Optional<GroupMember> findByGroupIdAndUserId(Long groupId, Long userId) {
        return find("active = true and group.id = ?1 and user.id = ?2", groupId, userId).firstResultOptional();
    }

    public boolean isMember(PlayerGroup group, User user) {
        return count("active = true and group = ?1 and user = ?2", group, user) > 0;
    }

    public List<GroupMember> findByGroup(PlayerGroup group) {
        return list("""
                select m from GroupMember m
                join fetch m.user u left join fetch u.city c left join fetch c.state
                where m.active = true and m.group = ?1
                """, group);
    }

    /** Uma página das participações do usuário, por nome do grupo. */
    public List<GroupMember> findByUser(User user, int page, int size) {
        return find("""
                select m from GroupMember m join fetch m.group g
                where m.active = true and g.active = true and m.user = ?1
                order by g.name, g.id
                """, user).page(page, size).list();
    }

    public long countByGroup(PlayerGroup group) {
        return count("active = true and group = ?1", group);
    }

    /** Quantos membros cada grupo tem, numa consulta só. Grupo sem membros não aparece. */
    public Map<Long, Long> countByGroups(List<PlayerGroup> groups) {
        if (groups.isEmpty()) {
            return Map.of();
        }
        return getEntityManager().createQuery("""
                        select m.group.id, count(m) from GroupMember m
                        where m.active = true and m.group in :groups group by m.group.id
                        """, Object[].class)
                .setParameter("groups", groups).getResultStream()
                .collect(Collectors.toMap(row -> (Long) row[0], row -> (Long) row[1]));
    }

    /** Em quais desses grupos o usuário está. */
    public Set<Long> findJoinedGroupIds(User user, List<PlayerGroup> groups) {
        if (groups.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(getEntityManager().createQuery("""
                        select m.group.id from GroupMember m
                        where m.active = true and m.user = :user and m.group in :groups
                        """, Long.class)
                .setParameter("user", user).setParameter("groups", groups).getResultList());
    }

    public long countAdmins(PlayerGroup group) {
        return count("active = true and group = ?1 and role = ?2", group, GroupRole.ADMIN);
    }

    /** Encerra todas as participações do grupo que está sendo excluído. */
    public void excludeAllOf(PlayerGroup group, Instant now) {
        update("active = false, exclusionDate = ?1, updateDate = ?1 where active = true and group = ?2", now, group);
    }

    /** Quem recebe os avisos do grupo: contas desativadas ficam de fora. */
    public List<Long> findMemberUserIds(PlayerGroup group) {
        return list("active = true and user.active = true and group = ?1", group).stream()
                .map(m -> m.getUser().getId())
                .toList();
    }
}
