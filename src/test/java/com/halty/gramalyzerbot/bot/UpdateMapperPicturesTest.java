package com.halty.gramalyzerbot.bot;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.message.Message;
import org.telegram.telegrambots.meta.api.objects.photo.PhotoSize;
import org.telegram.telegrambots.meta.api.objects.VideoNote;
import org.telegram.telegrambots.meta.api.objects.Video;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Which of a post's pictures the bot keeps for post lists. */
class UpdateMapperPicturesTest {

    private static PhotoSize size(String id, int width) {
        PhotoSize s = new PhotoSize();
        s.setFileId(id);
        s.setFileUniqueId("u-" + id);
        s.setWidth(width);
        s.setHeight(width * 3 / 4);
        return s;
    }

    @Test
    void aPhotoKeepsTheSmallestSizeThatStillLooksSharp() {
        Message m = new Message();
        m.setPhoto(List.of(size("tiny", 90), size("list", 320), size("big", 800), size("huge", 1280)));
        assertEquals("list", UpdateMapper.pictureOf(m));
        m.setPhoto(List.of(size("tiny", 90), size("small", 240)));
        assertEquals("small", UpdateMapper.pictureOf(m), "a photo smaller than a list picture keeps its biggest size");
    }

    @Test
    void videosKeepTheirThumbnailAndTextKeepsNothing() {
        Message video = new Message();
        Video v = new Video();
        v.setThumbnail(size("frame", 320));
        video.setVideo(v);
        assertEquals("frame", UpdateMapper.pictureOf(video));

        Message round = new Message();
        VideoNote note = new VideoNote();
        note.setThumbnail(size("circle", 240));
        round.setVideoNote(note);
        assertEquals("circle", UpdateMapper.pictureOf(round));

        Message text = new Message();
        text.setText("Hello");
        assertNull(UpdateMapper.pictureOf(text));
        Message noThumb = new Message();
        noThumb.setVideo(new Video());
        assertNull(UpdateMapper.pictureOf(noThumb));
    }
}
