package dev.graffiti.camera;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CameraFreezeControllerTest {
    @AfterEach
    void cleanup() {
        CameraFreezeController.unfreeze();
    }

    @Test
    void hidesWorldPlayersOnlyWhileCameraIsFrozen() {
        CameraFreezeController.unfreeze();
        assertFalse(CameraFreezeController.isFrozen());
        assertFalse(CameraFreezeController.shouldHideWorldEntity(null));
        assertFalse(CameraFreezeController.shouldHideWorldPlayer(false, true));
        assertFalse(CameraFreezeController.shouldHideWorldPlayer(false, false));

        FrozenCameraSnapshot snap = new FrozenCameraSnapshot(
                Vec3.ZERO,
                0.0f,
                0.0f,
                70.0f,
                new Vec3(0.0, 0.0, -1.0),
                new Vec3(0.0, 1.0, 0.0),
                new Vec3(1.0, 0.0, 0.0),
                16.0f / 9.0f);
        CameraFreezeController.freezeSnapshot(snap);

        assertTrue(CameraFreezeController.isFrozen());
        assertFalse(CameraFreezeController.shouldHideWorldEntity(null));
        assertTrue(CameraFreezeController.shouldHideWorldPlayer(CameraFreezeController.isFrozen(), true));
        assertFalse(CameraFreezeController.shouldHideWorldPlayer(CameraFreezeController.isFrozen(), false));

        CameraFreezeController.setZoomWindow(new FrozenCameraSnapshot.NormalizedWindow(0.25, 0.25, 0.75, 0.75));
        assertTrue(CameraFreezeController.shouldHideWorldPlayer(CameraFreezeController.isFrozen(), true));

        CameraFreezeController.unfreeze();
        assertFalse(CameraFreezeController.isFrozen());
        assertFalse(CameraFreezeController.shouldHideWorldPlayer(CameraFreezeController.isFrozen(), true));
    }
}
