package jerry.backup.media.repository;

import jerry.backup.media.data.MediaContent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

public interface MediaContentRepository extends JpaRepository<MediaContent, Long> {

    Optional<MediaContent> findByContentSha256(String contentSha256);

    List<MediaContent> findByIdGreaterThanOrderByIdAsc(Long afterId, Pageable pageable);
}
