package com.halty.gramalyzerbot.channel;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface ChannelRepository extends JpaRepository<Channel, Long> {

    Optional<Channel> findByTelegramChatId(Long telegramChatId);

    Optional<Channel> findByWorkspaceChannelId(String workspaceChannelId);

    List<Channel> findAllByDemoFalseAndActiveTrue();

    Page<Channel> findAllByOrderByIdDesc(Pageable pageable);

    long countByDemoFalse();

    List<Channel> findAllByUsernameIgnoreCaseAndDemoFalse(String username);

    /** Where the channel's views came from and when; a narrow update so a reading never undoes a settings change. */
    @Modifying
    @Transactional
    @Query("update Channel c set c.viewsSource = :source, c.viewsCheckedAt = :at, c.viewsFullAt = coalesce(:fullAt, c.viewsFullAt) where c.id = :id")
    int markViews(@Param("id") Long id, @Param("source") String source, @Param("at") java.time.Instant at, @Param("fullAt") java.time.Instant fullAt);
}
