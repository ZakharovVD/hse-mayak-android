package app.mayak.transfer;

/** Hann-windowed 1024-point FFT of the actual 48 kHz modem PCM. Levels are dBFS. */
final class ChatSpectrum {
    static final int N = 1024, HALF = N / 2;
    static final float HZ = (float) SoundModem.SAMPLE_RATE / N;
    record Frame(float[] db, int widePeak, int upperPeak, int carrierBin) {
        boolean busy() { return carrierBin >= 0; }
    }
    private final double[] re = new double[N], im = new double[N], window = new double[N];
    private final double[] cos = new double[HALF], sin = new double[HALF];
    private final int[] reverse = new int[N];
    ChatSpectrum() {
        for (int i=0; i<N; i++) {
            window[i] = .5 - .5 * Math.cos(2 * Math.PI * i / N);
            reverse[i] = Integer.reverse(i) >>> 22;
        }
        for (int i=0; i<HALF; i++) {
            cos[i]=Math.cos(2*Math.PI*i/N); sin[i]=-Math.sin(2*Math.PI*i/N);
        }
    }
    Frame measure(short[] pcm, int offset, int count) {
        int n=Math.min(count,N), start=offset+count-n;
        for (int i=0; i<N; i++) {
            re[reverse[i]]=i<n ? pcm[start+i]*window[i]/32768.0 : 0;
            im[reverse[i]]=0;
        }
        for (int width=2; width<=N; width*=2) {
            int half=width/2;
            for (int a=0; a<N; a+=width) for (int j=0; j<half; j++) {
                int l=a+j, r=l+half, k=j*N/width;
                double x=re[r]*cos[k]-im[r]*sin[k], y=re[r]*sin[k]+im[r]*cos[k];
                re[r]=re[l]-x; im[r]=im[l]-y; re[l]+=x; im[l]+=y;
            }
        }
        float[] db=new float[HALF+1];
        for (int k=0; k<=HALF; k++) {
            double power=(re[k]*re[k]+im[k]*im[k])*16/(N*N);
            db[k]=(float)(10*Math.log10(Math.max(1e-12,power)));
        }
        int wide=peak(db,1,HALF), upper=peak(db,384,HALF);
        // Each modem tone occupies a narrow bin. A wide microphone noise hump can be
        // the loudest feature on the display while a quieter packet sits in another band.
        int carrier = narrowCarrier(db, 472, 488, -83);
        if (carrier < 0) carrier = narrowCarrier(db, 440, 456, -83);
        if (carrier < 0) carrier = narrowCarrier(db, 384, 400, -83);
        if (carrier < 0 && wide >= 40 && wide <= 136 && db[wide] > -50
                && prominence(db, wide) >= 7) carrier = wide;
        return new Frame(db, wide, upper, carrier);
    }

    private static int narrowCarrier(float[] db, int first, int end, double minimum) {
        int selected = -1;
        for (int bin = first; bin < end; bin++) {
            if (db[bin] <= minimum || db[bin] < db[bin - 1] || db[bin] < db[bin + 1]) continue;
            if (prominence(db, bin) >= 9 && (selected < 0 || db[bin] > db[selected])) selected = bin;
        }
        return selected;
    }

    private static float prominence(float[] db, int bin) {
        return db[bin] - Math.max(db[bin - 2], db[bin + 2]);
    }
    private static int peak(float[] db,int low,int end) {
        int best=low;
        double noise=0;
        for (int k=low; k<end; k++) {
            noise+=db[k];
            if(db[k]>db[best]) best=k;
        }
        return db[best]>-83 && db[best]>noise/(end-low)+12 ? best : -1;
    }
}
