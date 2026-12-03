package com.pagelens.core.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pagelens.testsupport.TestMedia;

/** Pure parts of the media cache: host allowlist, URL logging, path safety, settings validation, resizing. */
class MediaCacheUnitTest {

    @TempDir
    Path tmp;

    @Test
    void onlyMetaCdnHostsAreAllowed() {
        List<String> meta = List.of("cdninstagram.com", "fbcdn.net");
        assertThat(CdnDownloader.allowed("scontent-ams2-1.cdninstagram.com", meta)).isTrue();
        assertThat(CdnDownloader.allowed("video.xx.fbcdn.net", meta)).isTrue();
        assertThat(CdnDownloader.allowed("fbcdn.net", meta)).isTrue();
        assertThat(CdnDownloader.allowed("evilfbcdn.net", meta)).isFalse(); // dot boundary
        assertThat(CdnDownloader.allowed("fbcdn.net.evil.com", meta)).isFalse();
        assertThat(CdnDownloader.allowed("", meta)).isFalse();
    }

    @Test
    void loggedUrlsDropTheSignedQueryString() {
        URI uri = URI.create("https://scontent.cdninstagram.com/v/t51/123_n.jpg?oh=SIGNATURE&oe=ABC&_nc_sid=x");
        assertThat(CdnDownloader.describe(uri)).isEqualTo("https://scontent.cdninstagram.com/v/t51/123_n.jpg");
    }

    @Test
    void mediaIdsBecomeSafeFolderNames() {
        assertThat(MediaCacheService.safe("18000000000000001")).isEqualTo("18000000000000001");
        assertThat(MediaCacheService.safe("../../etc")).isEqualTo("______etc");
        assertThatThrownBy(() -> MediaCacheService.safe("")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void settingsAreValidated() {
        MediaCacheSettings.validate(new MediaCacheSettings.Values(50, 0.3, 1000, 10, 3));
        assertThatThrownBy(() -> MediaCacheSettings.validate(new MediaCacheSettings.Values(-1, 0.3, 1000, 10, 3)))
                .hasMessageContaining("last");
        assertThatThrownBy(() -> MediaCacheSettings.validate(new MediaCacheSettings.Values(50, 1.0, 1000, 10, 3)))
                .hasMessageContaining("sceneThreshold");
        assertThatThrownBy(() -> MediaCacheSettings.validate(new MediaCacheSettings.Values(50, 0.3, -5, 10, 3)))
                .hasMessageContaining("minGapMs");
        assertThatThrownBy(() -> MediaCacheSettings.validate(new MediaCacheSettings.Values(50, 0.3, 1000, 0, 3)))
                .hasMessageContaining("maxFrames");
        assertThatThrownBy(() -> MediaCacheSettings.validate(new MediaCacheSettings.Values(50, 0.3, 1000, 10, 21)))
                .hasMessageContaining("fallbackFrames");
    }

    @Test
    void imagesAreShrunkToTheLongestSideAndNeverEnlarged() throws Exception {
        Path big = tmp.resolve("big.png");
        Files.write(big, TestMedia.image(3000, 1500, Color.RED, "png"));
        ImageResizer.Result r = ImageResizer.toJpeg(big, tmp.resolve("big.jpg"), 1568);
        assertThat(r).isEqualTo(new ImageResizer.Result(1568, 784));
        assertThat(ImageResizer.size(tmp.resolve("big.jpg"))).isEqualTo(r);

        Path small = tmp.resolve("small.png");
        Files.write(small, TestMedia.image(400, 600, Color.BLUE, "png"));
        assertThat(ImageResizer.toJpeg(small, tmp.resolve("small.jpg"), 1568)).isEqualTo(new ImageResizer.Result(400, 600));

        Path junk = tmp.resolve("junk.bin");
        Files.writeString(junk, "not an image");
        assertThatThrownBy(() -> ImageResizer.toJpeg(junk, tmp.resolve("junk.jpg"), 1568))
                .hasMessageContaining("unsupported image format");
        assertThat(ImageResizer.size(junk)).isNull();
    }
}
