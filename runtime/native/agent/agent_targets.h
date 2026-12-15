#pragma once

/** True when libagent is loaded in /system/bin/cameraserver (global camera hook site). */
bool agent_in_cameraserver();

/** True when loaded in a normal app process (audio hooks). */
bool agent_in_app_process();

/** cameradetector / camera verification APK (wrap + Bp camera hooks). */
bool agent_is_camera_verify_app();
