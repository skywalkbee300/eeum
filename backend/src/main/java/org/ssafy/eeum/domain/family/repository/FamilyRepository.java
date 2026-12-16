package org.ssafy.eeum.domain.family.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.ssafy.eeum.domain.auth.entity.User;
import org.ssafy.eeum.domain.family.entity.Family;

import java.util.Optional;

public interface FamilyRepository extends JpaRepository<Family, Integer> {
    Optional<Family> findByInviteCode(String inviteCode);

    Optional<Family> findByUser(User user);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM Family f WHERE f.id = :familyId")
    Optional<Family> findByIdForAlbumUpdate(@Param("familyId") Integer familyId);
}
