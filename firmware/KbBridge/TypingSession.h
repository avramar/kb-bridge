#pragma once

#include <stdint.h>

// Access under the same lock as the event queue.
class TypingSession {
 public:
  bool connect(uint16_t handle) {
    if (connected_) return false;
    owner_ = handle;
    connected_ = true;
    return true;
  }

  bool owns(uint16_t handle) const { return connected_ && owner_ == handle; }
  bool connected() const { return connected_; }

  bool disconnect(uint16_t handle) {
    if (!owns(handle)) return false;
    stop();
    connected_ = false;
    return true;
  }

  void setUsbOnline(bool online) {
    if (usbOnline_ && !online && connected_) stop();
    usbOnline_ = online;
  }

  void stop() { aborted_ = abortPending_ = true; }
  void overflow() { overflow_ = abortPending_ = true; }
  bool abortPending() const { return abortPending_; }
  bool aborted() const { return aborted_; }
  bool overflowed() const { return overflow_; }
  bool usbOnline() const { return usbOnline_; }
  bool acceptsInput() const { return connected_ && !abortPending_ && !aborted_ && !overflow_; }
  bool canType() const { return usbOnline_ && acceptsInput(); }

  // Keep the rejection flags set until the controller explicitly clears them.
  template <typename ResetQueue>
  void finishAbort(ResetQueue resetQueue) {
    resetQueue();
    abortPending_ = false;
  }
  void clear() {
    if (!abortPending_) aborted_ = overflow_ = false;
  }

 private:
  uint16_t owner_ = 0;
  bool connected_ = false;
  bool usbOnline_ = false;
  bool abortPending_ = false;
  bool aborted_ = false;
  bool overflow_ = false;
};
