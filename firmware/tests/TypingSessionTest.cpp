#include "../KbBridge/TypingSession.h"
#include <cassert>
#include <deque>

static void stopRejectsInputUntilTheWorkerHasClearedTheQueue() {
  TypingSession session;
  assert(session.connect(1));
  session.setUsbOnline(true);
  assert(session.canType());

  session.stop();
  session.clear();
  assert(session.abortPending() && session.aborted());
  assert(!session.acceptsInput() && !session.canType());

  std::deque<int> pending{2, 3};
  session.finishAbort([&] { pending.clear(); });
  assert(pending.empty());
  assert(!session.acceptsInput());
  session.clear();
  assert(session.canType());
}

static void disconnectCancelsOnlyTheOwningConnection() {
  TypingSession session;
  assert(session.connect(1));
  session.setUsbOnline(true);
  assert(!session.connect(2));
  assert(!session.disconnect(2) && session.canType());

  assert(session.disconnect(1));
  assert(session.abortPending() && !session.canType());
  assert(session.connect(2));
  assert(!session.owns(1) && session.owns(2));
  session.clear();
  assert(!session.acceptsInput());
  std::deque<int> pending{2, 3};
  session.finishAbort([&] { pending.clear(); });
  session.clear();
  assert(pending.empty() && session.canType());
}

static void usbLossInterruptsTypingAndRemainsLatchedAfterReconnect() {
  TypingSession session;
  assert(session.connect(1));
  assert(session.acceptsInput() && !session.canType()); // Waiting for the first USB host still works.
  session.setUsbOnline(true);
  assert(session.canType());

  session.setUsbOnline(false);
  assert(session.abortPending() && !session.canType());
  session.setUsbOnline(true);
  assert(session.aborted() && !session.canType());
  std::deque<int> pending{2, 3};
  session.finishAbort([&] { pending.clear(); });
  assert(!session.canType());
  session.clear();
  assert(pending.empty() && session.canType());
}

int main() {
  stopRejectsInputUntilTheWorkerHasClearedTheQueue();
  disconnectCancelsOnlyTheOwningConnection();
  usbLossInterruptsTypingAndRemainsLatchedAfterReconnect();
}
