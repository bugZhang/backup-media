package jerry.backup.media.data;

import lombok.Data;

import javax.persistence.*;

@Data
@Entity
@Table(name = "media_content")
public class MediaContent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64, unique = true)
    private String contentSha256;

    @Column(nullable = false)
    private Long fileSize;

    @Column(nullable = false)
    private String targetFilePath;
}
