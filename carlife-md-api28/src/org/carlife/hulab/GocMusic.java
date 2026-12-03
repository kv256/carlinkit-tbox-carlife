package org.carlife.hulab;

import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** Phone Bluetooth music played by the box's goc stack (sdsdk816).
 *
 * That player is no Android media session, so Android media keys never reach it: the system
 * hands them to the last media-button receiver instead (another app). Bluetooth music is driven
 * with sdsdk816's own commands (/system/config.ini), as the launcher's music card does:
 * MS play, MB pause, MD next, ME previous.
 * The state comes from carlife-daemon.sh:
 * "MU prevMU uptimeSeconds playStarts avrcpMedia mediaStarts", where MU comes from sdsdk816's
 * send_ind::MU / MA / MB (1 not connected, 3 connected, 4 playing), playStarts counts changes
 * to 4, avrcpMedia is 1 only when AVRCP confirms real media playback (0 for AVDTP-only chimes),
 * and mediaStarts counts transitions of avrcpMedia to 1.
 */
final class GocMusic {
    static final String STATE_FILE="/cache/carlife/bt.music";
    static final int PLAYING=4, CONNECTED=3;

    final int state,previous;final long changedElapsedMs,playStarts;
    final boolean mediaPlaying;final long mediaStarts;
    private GocMusic(int state,int previous,long changedElapsedMs,long playStarts,boolean mediaPlaying,long mediaStarts){
        this.state=state;this.previous=previous;this.changedElapsedMs=changedElapsedMs;
        this.playStarts=playStarts;this.mediaPlaying=mediaPlaying;this.mediaStarts=mediaStarts;
    }

    /** null when unknown (daemon watcher not running yet or file unreadable). */
    static GocMusic read(){
        try(BufferedReader r=new BufferedReader(new FileReader(STATE_FILE))){
            String line=r.readLine();if(line==null)return null;
            String[] f=line.trim().split("\\s+");if(f.length<3)return null;
            int st=Integer.parseInt(f[0]),prev=Integer.parseInt(f[1]);
            // /proc/uptime and elapsedRealtime() are both CLOCK_BOOTTIME.
            long changed=(long)(Double.parseDouble(f[2])*1000);
            long starts=f.length>3?Long.parseLong(f[3]):-1;
            boolean media=f.length>4?Integer.parseInt(f[4])!=0:st==PLAYING;
            long mStarts=f.length>5?Long.parseLong(f[5]):starts;
            return new GocMusic(st,prev,changed,starts,media,mStarts);
        }catch(IOException|RuntimeException e){return null;}
    }
    static boolean playingNow(){GocMusic m=read();return m!=null&&m.state==PLAYING;}
    /** Playing now, or stopped at most withinMs ago (the phone pauses for a call about when the HU
     *  takes music focus, in either order). */
    static boolean playingWithin(long withinMs){
        GocMusic m=read();if(m==null)return false;
        return m.state==PLAYING||(m.previous==PLAYING&&m.state==CONNECTED&&SystemClock.elapsedRealtime()-m.changedElapsedMs<=withinMs);
    }
    /** goc command for a CarLife media hard key, or null if the key is not a transport key. */
    static String commandForKey(int carlifeKey){
        switch(carlifeKey){
            case 0x1f:return "MS"; // MEDIA_START
            case 0x20:return "MB"; // MEDIA_STOP
            case 0x10:return "MD"; // SEEK_ADD -> next
            case 0x0f:return "ME"; // SEEK_SUB -> previous
            default:return null;
        }
    }
    static String describe(){GocMusic m=read();return m==null?"unknown":m.state+"<-"+m.previous;}
}
