package app.mayak.transfer;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.Test;

public final class ChatRecoveryTest {
    private final ChatLink sender = new ChatLink(10, "HONOR", new Random(42));
    private final ChatLink receiver = new ChatLink(20, "Samsung", new Random(42));
    private final long id = sender.newMessage();
    private final ChatLink.Message message = new ChatLink.Message(
            new Protocol.Payload(Protocol.Kind.TEXT, "", "Повтор".getBytes(StandardCharsets.UTF_8)),
            SoundProfile.ULTRA, new SoundTuning(18, 500, 2, 250, true, true), id);

    private static ChatLink.Control control(ChatLink link, int stage, long at) {
        var action = link.next(at);
        assertTrue("Expected a control frame at " + at, action instanceof ChatLink.Control);
        var frame = (ChatLink.Control) action;
        assertEquals(stage, frame.stage());
        return frame;
    }

    private static ChatLink.Retry retry(ChatLink link, int attempt, long at) {
        var action = link.next(at);
        assertTrue("Expected a retry at " + at, action instanceof ChatLink.Retry);
        var retry = (ChatLink.Retry) action;
        assertEquals(attempt, retry.attempt());
        return retry;
    }

    private ChatLink.Control fromReceiver(int stage) {
        return new ChatLink.Control(stage, receiver.self, id, "Samsung");
    }

    @Test public void receiptStopsBothProbesAndRetriesForTheMatchingMessage() {
        sender.opened(0);
        sender.sent(message, 0);
        var other = new ChatLink.Message(message.payload(), message.profile(), message.tuning(), sender.newMessage());
        sender.sent(other, 0);
        assertTrue(sender.heard(fromReceiver(ChatLink.DELIVERED), 3000));
        assertEquals(other.id(), control(sender, ChatLink.CHECK, 32000).reference());
    }

    @Test public void probeRecoversLostAcknowledgementWithoutResendingPayload() {
        sender.opened(0);
        receiver.opened(0);
        sender.sent(message, 0);
        receiver.receipt(id, ChatLink.SEEN, 10);
        var check = control(sender, ChatLink.CHECK, 32000);
        sender.finished(check, true, 32000);
        assertEquals(check, ChatLink.parse(check.bytes()));
        assertTrue(receiver.heard(check, 32000));
        receiver.reply(id, ChatLink.DELIVERED, 32000);
        var ack = control(receiver, ChatLink.SEEN, 35000);
        assertTrue(sender.heard(ack, 35000));
        assertFalse(sender.stillNeeded(check));
        control(sender, ChatLink.HELLO, 80000);
    }

    @Test public void missingResponseReschedulesSameMessageAfterAnInterruption() {
        sender.opened(0);
        receiver.opened(0);
        sender.sent(message, 0);
        // The reply needs a preceding transmitted check.
        sender.heard(fromReceiver(ChatLink.MISSING), 5000);
        var check = control(sender, ChatLink.CHECK, 32000);
        sender.finished(check, true, 32500);
        receiver.reply(id, ChatLink.MISSING, 32500);
        var missing = control(receiver, ChatLink.MISSING, 35000);
        assertEquals(missing, ChatLink.parse(missing.bytes()));
        assertTrue(sender.heard(missing, 35000));
        var first = retry(sender, 1, 39000);
        sender.finished(first, false, 39100);
        assertNull(sender.next(40000));
        var resumed = retry(sender, 1, 45000);
        assertEquals(first, resumed);
        var wire = resumed.message().forRetry();
        assertEquals(id, wire.id());
        assertSame(message.payload(), wire.payload());
        assertTrue(wire.tuning().highBand());
        assertEquals(2, wire.tuning().copies());
        assertTrue(sender.heard(fromReceiver(ChatLink.SEEN), 45500));
        assertFalse(sender.stillNeeded(resumed));
        assertFalse(sender.stillNeeded(check));
    }

    @Test public void lateDataSupersedesQueuedMissingResponse() {
        receiver.opened(0);
        receiver.reply(id, ChatLink.MISSING, 0);
        var negative = control(receiver, ChatLink.MISSING, 3000);
        receiver.receipt(id, ChatLink.DELIVERED, 3100);
        assertFalse(receiver.stillNeeded(negative));
        control(receiver, ChatLink.DELIVERED, 5200);
    }

    @Test public void noResponseTriggersAtMostTwoFullRetries() {
        sender.opened(0);
        sender.sent(message, 0);
        sender.finished(control(sender, ChatLink.CHECK, 32000), true, 32000);
        sender.finished(control(sender, ChatLink.CHECK, 52000), true, 52000);
        sender.finished(retry(sender, 1, 72000), true, 72000);
        sender.finished(control(sender, ChatLink.CHECK, 98000), true, 98000);
        sender.finished(control(sender, ChatLink.CHECK, 118000), true, 118000);
        sender.finished(retry(sender, 2, 138000), true, 138000);
        sender.finished(control(sender, ChatLink.CHECK, 164000), true, 164000);
        sender.finished(control(sender, ChatLink.CHECK, 182000), true, 182000);
        control(sender, ChatLink.HELLO, 230000);
    }

    @Test public void duplicateDataDoesNotCreateSecondBubbleAndCanRefreshReceipt() {
        byte[] compact = Protocol.soundFrames(message.payload(), true, id).get(0);
        byte[] wire = Protocol.expandSoundPacket(compact);
        var inbox = new Protocol.SoundInbox(null, ChatLink.DEDUPLICATION_WINDOW);
        assertNotNull(inbox.accept(wire, 2000));
        assertNull(inbox.accept(wire, 32000));
        assertTrue(inbox.wasDelivered(id, 32000));
        assertFalse(inbox.wasDelivered(id, 303000));
        receiver.opened(0);
        receiver.receipt(id, ChatLink.DELIVERED, 2000);
        for (int at : new int[]{5000, 25000, 45000}) {
            receiver.finished(control(receiver, ChatLink.DELIVERED, at), true, at);
        }
        receiver.duplicate(id, 65000);
        receiver.duplicate(id, 65100);
        control(receiver, ChatLink.DELIVERED, 67200);
    }

    @Test public void controlFramesRejectWrongDirectionWithoutChangingTheWireHeader() {
        assertNull(ChatLink.parse(fromReceiver(ChatLink.CHECK).bytes()));
        var ownMissing = new ChatLink.Control(ChatLink.MISSING, sender.self, id, "HONOR");
        assertNull(ChatLink.parse(ownMissing.bytes()));
        assertTrue(ChatLink.isControl(fromReceiver(ChatLink.MISSING).bytes()));
        assertNull(new Protocol.SoundInbox().accept(fromReceiver(ChatLink.MISSING).bytes(), 0));
    }
}
