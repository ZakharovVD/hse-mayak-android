package app.mayak.transfer;

import java.util.List;

/** Maps the AudioTrack playback head to the message's packet, copy and silent gap. */
final class ChatPlayback {
    record Position(int packet, int packets, int copy, int copies, boolean gap, long played, long total) {
        int percent() { return (int)(100 * played / total); }
        int secondsLeft() { return (int)((total - played + SoundModem.SAMPLE_RATE - 1) / SoundModem.SAMPLE_RATE); }
    }
    final long total;
    private final int[] lengths;
    private final int copies, gap;
    ChatPlayback(List<byte[]> frames, SoundProfile profile, SoundTuning tuning) {
        copies=tuning.copies(); gap=tuning.gapSamples(); lengths=new int[frames.size()];
        long size=(long)(frames.size()*copies-1)*gap;
        for(int i=0;i<lengths.length;i++) { lengths[i]=profile.packetSamples(frames.get(i)); size+=(long)copies*lengths[i]; }
        total=size;
    }
    Position at(long head) {
        long played=Math.max(0,Math.min(head,total)), offset=played;
        for(int i=0;i<lengths.length;i++) for(int c=1;c<=copies;c++) {
            if(i!=0 || c!=1) {
                if(offset<gap) return new Position(i+1,lengths.length,c,copies,true,played,total);
                offset-=gap;
            }
            if(offset<lengths[i]) return new Position(i+1,lengths.length,c,copies,false,played,total);
            offset-=lengths[i];
        }
        return new Position(lengths.length,lengths.length,copies,copies,false,played,total);
    }
}
