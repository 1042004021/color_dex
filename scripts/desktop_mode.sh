#!/system/bin/sh
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
sleep 5
settings put global force_desktop_mode_on_external_displays 1
settings put global enable_freeform_support 1
settings put global force_allow_on_external 1
settings put global force_resizable_activities 1
settings put secure mirror_built_in_display 0
# wait until the user unlocks (credential storage available), then start the service
i=0
while [ $i -lt 240 ]; do
  if dumpsys activity services dev.touchpad 2>/dev/null | grep -q "TouchpadService"; then
    break
  fi
  am start-foreground-service --user 0 -n dev.touchpad/.TouchpadService >/dev/null 2>&1
  sleep 3
  i=$((i+1))
done
