package ru.likeit.web;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PhotoLimitTest {

    @Test
    void allowsUpToTen() {
        assertDoesNotThrow(() -> ItemController.checkPhotoCapacity(9, 1));
        assertDoesNotThrow(() -> ItemController.checkPhotoCapacity(0, 10));
    }

    @Test
    void rejectsTheEleventh() {
        ApiException ex = assertThrows(ApiException.class, () -> ItemController.checkPhotoCapacity(10, 1));
        assertEquals(400, ex.getStatus());
        assertThrows(ApiException.class, () -> ItemController.checkPhotoCapacity(0, 11));
    }
}
