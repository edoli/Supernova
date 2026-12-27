package com.supernova.ocrlab;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.app.UiAutomation;
import android.graphics.*;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.os.health.SystemHealthManager;
import android.view.accessibility.AccessibilityNodeInfo;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;

/** Isolated, offline benchmark. Report metrics only. Never print recognized text. */
public final class OcrBench extends Instrumentation {
    private Bundle args;
    private TextRecognizer engine;
    private long start;
    private static final String TALK = "com.kakao.talk";

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        args = arguments;
        start = System.nanoTime();
        start();
    }
    private static int us(long t) { return (int)((System.nanoTime()-t)/1000); }
    private void emit(JSONObject data) {
        Bundle out = new Bundle();
        out.putString("stream", data + "\n");
        sendStatus(1,out);
    }
    private static void require(boolean value, String reason) {
        if (!value) throw new IllegalStateException(reason);
    }
    private String recognize(Bitmap bitmap) throws Exception {
        return Tasks.await(engine.process(InputImage.fromBitmap(bitmap,0)), 15,TimeUnit.SECONDS).getText();
    }
    private static String norm(String text) {
        return Normalizer.normalize(text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("[\\s\\p{Z}\\p{Cf}]+","");
    }
    private static int distance(String s,String t) {
        int[] row=new int[t.length()+1];
        for (int j=0;j<row.length;j++) row[j]=j;
        for (int i=0;i<s.length();i++) {
            int prev=row[0]++;
            for (int j=1;j<row.length;j++) {
                int before=row[j];
                row[j]=Math.min(prev+(s.charAt(i)==t.charAt(j-1)?0:1),Math.min(row[j-1],before)+1);
                prev=before;
            }
        }
        return row[t.length()];
    }

    private static final String[] HEADERS = {
        "문제에 대한 이해","접근 방법과 근거","선행 연구와의 차별점","사용할 AI 모델",
        "에이전트·도구","연구 단계별 AI 역할과","사람의 역할","실험 기록(로그)","관리 방법"
    };
    private static final String[] NUMBERS = {"2.1","2.2","2.3","3.1","3.2","3.3"};
    private static int hits(String observed,String[] fields) {
        int found=0;
        for (String f:fields) if(observed.contains(norm(f))) found++;
        return found;
    }

    private static final class Sample {
        final Bitmap pixels;
        final String[] lines;
        Sample(Bitmap b, String... truth) { pixels=b; lines=truth; }
    }

    private static Sample synthetic(String kind, int seed) {
        int size;
        int w=1080, h=2316;
        switch (kind) {
            case "region": w=690; h=318; size=36; break;
            case "small": size=18; break;
            case "tiny": size=13; break;
            case "half": w=540; h=1158; size=18; break;
            default: size=36;
        }
        int pin=102793+seed*731;
        String[] text={
            "오후 3시 20분까지 도착해 주세요",
            "주문번호 "+pin+" 확인 완료",
            "사용할 AI 모델과 에이전트 도구",
            "다음 주 수요일 회의 장소 변경",
            "연구계획서 접수 마감 1월 7일",
            "서울시 종로구 세종대로 175",
            "결제 금액 57,400원 (부가세 포함)",
            "회의실 B-"+(312+seed)+" 예약 내역",
            "2027-02-18 16:35 배송 예정",
            "파일을 다운로드할 수 없습니다",
            "고객센터 운영 시간 09:00~18:00",
            "비밀번호 및 계정 설정",
            "다음 단계로 진행하시겠습니까?",
            "3.1 사용할 AI 모델 선택",
            "3.2 연구 단계별 역할 분담",
            "버전 v2.07 / Android 17",
            "메시지 알림을 일시 중지합니다",
            "이번 달 데이터 사용량 4.87 GB"
        };
        int n=kind.equals("region")?3:text.length;
        String[] truth=new String[n];
        Bitmap b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(b);
        boolean dark=kind.equals("dark");
        c.drawColor(dark?0xff18191c:0xfffafafa);
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(size);
        p.setColor(dark?0xfff3f3f3:0xff222222);
        for(int i=0;i<n;i++) {
            String line=text[(i+3*seed)%text.length];
            int x=w/25+seed%4;
            require(x+p.measureText(line)<w,"clipped");
            c.drawText(line,x,(i+0.65f)*h/n,p);
            truth[i]=line;
        }
        return new Sample(b,truth);
    }

    private void measure(String kind, Sample[] samples, int repeats) throws Exception {
        JSONArray times=new JSONArray();
        int chars=0, errors=0, fields=0, matched=0, exact=0, section=0, requested=0;
        long cpu=Process.getElapsedCpuTime();
        long elapsed=System.nanoTime();
        for(int i=0;i<repeats;i++) {
            Sample sample=samples[i%samples.length];
            long before=System.nanoTime();
            String result=recognize(sample.pixels);
            times.put(us(before));
            if(i>=samples.length) continue;
            String got=norm(result);
            if(sample.lines.length==0) {
                fields+=HEADERS.length;
                matched+=hits(got,HEADERS);
                section+=hits(got,NUMBERS);
                if (got.contains("3.1")) requested++;
            } else {
                String expected=norm(String.join("",sample.lines));
                chars+=expected.length();
                errors+=distance(expected,got);
                if (expected.equals(got)) exact++;
                fields+=sample.lines.length;
                matched+=hits(got,sample.lines);
            }
        }
        emit(new JSONObject().put("case",kind).put("us",times)
            .put("elapsedUs",us(elapsed)).put("cpuMs",Process.getElapsedCpuTime()-cpu)
            .put("w",samples[0].pixels.getWidth()).put("h",samples[0].pixels.getHeight())
            .put("unique",samples.length).put("chars",chars).put("errors",errors)
            .put("fields",fields).put("hits",matched).put("exact",exact).put("sections",section)
            .put("requested",requested));
        for(Sample sample:samples) sample.pixels.recycle();
    }
    private static Sample[] set(String kind,int n) {
        Sample[] samples=new Sample[n];
        for(int i=0;i<n;i++) samples[i]=synthetic(kind,i);
        return samples;
    }

    private static String sha(String text) throws Exception {
        byte[] data=MessageDigest.getInstance("SHA-256").digest(text.trim().getBytes(StandardCharsets.UTF_8));
        StringBuilder out=new StringBuilder();
        for(byte b:data) out.append(Integer.toHexString(256+(b&255)).substring(1));
        return out.toString();
    }
    private static String label(AccessibilityNodeInfo n) {
        CharSequence value=n.getText();
        if(value==null || value.length()==0) value=n.getContentDescription();
        return value==null ? "" : value.toString();
    }
    private AccessibilityNodeInfo node(UiAutomation ui, String id, String digest) throws Exception {
        require(!getContext().getSystemService(KeyguardManager.class).isKeyguardLocked(),"locked");
        AccessibilityNodeInfo root=ui.getRootInActiveWindow();
        require(root!=null && TALK.contentEquals(root.getPackageName()),"scope");
        AccessibilityNodeInfo match=null;
        for(AccessibilityNodeInfo n:root.findAccessibilityNodeInfosByViewId(TALK+":id/"+id)) {
            if (!n.isVisibleToUser() || n.isPassword() || !TALK.contentEquals(n.getPackageName())) continue;
            if (digest!=null && !sha(label(n)).equals(digest)) continue;
            require(match==null,"ambiguous");
            match=n;
        }
        require(match!=null,"missing");
        return match;
    }
    private static Rect box(AccessibilityNodeInfo n) {
        Rect r=new Rect();
        n.getBoundsInScreen(r);
        return r;
    }
    private static Bitmap crop(Bitmap source,Rect bounds) {
        require(new Rect(0,0,source.getWidth(),source.getHeight()).contains(bounds),"bounds");
        return Bitmap.createBitmap(source,bounds.left,bounds.top,bounds.width(),bounds.height());
    }

    private void verifyScope(UiAutomation ui) {
        require(!getContext().getSystemService(KeyguardManager.class).isKeyguardLocked(),"locked");
        AccessibilityNodeInfo root=ui.getRootInActiveWindow();
        require(root!=null && TALK.contentEquals(root.getPackageName()),"scope");
    }
    private Bitmap capture(UiAutomation ui) {
        verifyScope(ui);
        Bitmap raw=ui.takeScreenshot();
        require(raw!=null,"capture");
        Bitmap snap=raw.copy(Bitmap.Config.ARGB_8888,false);
        raw.recycle();
        verifyScope(ui);
        return snap;
    }
    private Rect locate(Bitmap screen,String expected) throws Exception {
        Rect found=null;
        for (Text.TextBlock block:Tasks.await(engine.process(InputImage.fromBitmap(screen,0)),15,TimeUnit.SECONDS).getTextBlocks()) {
            for (Text.Line line:block.getLines()) {
                if (sha(norm(line.getText())).equals(expected)) {
                    require(found==null,"ambiguous");
                    found=line.getBoundingBox();
                }
            }
        }
        return found;
    }
    // Read-only fallback when a client does not expose its message nodes.
    private void scan(boolean measure) throws Exception {
        UiAutomation ui=getUiAutomation();
        String expected=args.getString("room","");
        require(expected.matches("[a-f0-9]{64}"),"args");
        long t=System.nanoTime();
        Bitmap screen=capture(ui);
        int captureUs=us(t);
        Bitmap area = measure ? crop(screen,new Rect(128,104,357,250)) : screen;
        Rect r=locate(area,expected);
        if (measure && r==null) {
            // The Back icon can get grouped into the title line. Verify only the
            // approved name in the title area, excluding sender labels below.
            for (Text.TextBlock block:Tasks.await(engine.process(InputImage.fromBitmap(screen,0)),15,TimeUnit.SECONDS).getTextBlocks()) {
                for(Text.Line line:block.getLines()) {
                    Rect b=line.getBoundingBox();
                    if(b!=null && b.top<250 && b.left<380 && sha(norm(line.getText())).equals(expected)) r=b;
                }
            }
        }
        if(measure) area.recycle();
        int end=us(t);
        JSONObject metrics=new JSONObject().put("case","find").put("captureUs",captureUs).put("endUs",end);
        if(r!=null) metrics.put("match",r.flattenToString());
        emit(metrics);
        if(measure) {
            require(r!=null && r.top<250 && r.left<380,"room");
            Rect paper=Rect.unflattenFromString(args.getString("paper","").replace(',',' '));
            Rect msg=Rect.unflattenFromString(args.getString("bubble","").replace(',',' '));
            require(paper!=null && msg!=null && paper.bottom<=msg.top,"layout");
            Sample doc=new Sample(crop(screen,paper));
            String initial=norm(recognize(doc.pixels));
            require(hits(initial,HEADERS)>=2 && hits(initial,NUMBERS)>=2,"paper");
            // Best case for this specific form. Column location is supplied, not
            // discovered by the recognizer. Preserve the size of the original data.
            Bitmap left=crop(doc.pixels,new Rect(9,6,207,615));
            Sample column=new Sample(Bitmap.createScaledBitmap(left,left.getWidth()*3,left.getHeight()*3,true));
            left.recycle();
            Sample half=new Sample(Bitmap.createScaledBitmap(doc.pixels,paper.width()/2,paper.height()/2,true));
            Sample twice=new Sample(Bitmap.createScaledBitmap(doc.pixels,paper.width()*2,paper.height()*2,true));
            measure("attachment",new Sample[]{doc},20);
            measure("attachmentHalf",new Sample[]{half},15);
            measure("attachment2x",new Sample[]{twice},15);
            measure("column3x",new Sample[]{column},15);
            String[] keys=args.getString("fields","").split(",");
            require(keys.length>=2,"fields");
            JSONArray times=new JSONArray(), total=new JSONArray(), reads=new JSONArray();
            int hits=0, exact=0, requested=0;
            for(int i=0;i<12;i++) {
                t=System.nanoTime();
                Bitmap snap=capture(ui);
                Bitmap small=crop(snap,msg);
                times.put(us(t));
                long startRead=System.nanoTime();
                String text=recognize(small);
                reads.put(us(startRead));
                total.put(us(t));
                String normalized=norm(text);
                if(normalized.contains("3.1")) requested++;
                for(String key:keys) {
                    int size=Integer.parseInt(key.split(":")[0]);
                    for(int j=0;j+size<=normalized.length();j++) {
                        if(sha(normalized.substring(j,j+size)).equals(key.split(":")[1])) {
                            hits++;
                            break;
                        }
                    }
                }
                if(sha(norm(text)).equals(args.getString("reference",""))) exact++;
                snap.recycle();
                small.recycle();
            }
            emit(new JSONObject().put("case","capture").put("us",times).put("endUs",total)
                .put("ocrUs",reads).put("hits",hits).put("fields",12*keys.length).put("exact",exact)
                .put("requested",requested));
        }
        screen.recycle();
    }

    private void talk() throws Exception {
        UiAutomation ui=getUiAutomation();
        AccessibilityServiceInfo info=ui.getServiceInfo();
        info.flags|=AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        ui.setServiceInfo(info);
        SystemClock.sleep(400);
        String room=args.getString("room","");
        String message=args.getString("message","");
        node(ui,"toolbar_default_title_text",room);
        AccessibilityNodeInfo msg=node(ui,"message",message);
        String truth=label(msg);
        Rect line=box(msg);
        Rect paper=box(node(ui,"image",null));
        require(paper.width()==675 && paper.height()==619 && paper.bottom<line.top,"layout");
        JSONArray times=new JSONArray(), end=new JSONArray();
        Bitmap doc=null, chat=null;
        for (int i=0;i<12;i++) {
            node(ui,"toolbar_default_title_text",room);
            require(box(node(ui,"message",message)).equals(line) && box(node(ui,"image",null)).equals(paper),"changed");
            long t=System.nanoTime();
            Bitmap raw=ui.takeScreenshot();
            require(raw!=null,"capture");
            Bitmap snap=raw.copy(Bitmap.Config.ARGB_8888,false);
            raw.recycle();
            Bitmap small=crop(snap,paper);
            times.put(us(t));
            recognize(small);
            end.put(us(t));
            if (i==11) {
                doc=small;
                chat=crop(snap,line);
            } else small.recycle();
            snap.recycle();
        }
        node(ui,"toolbar_default_title_text",room);
        emit(new JSONObject().put("case","capture").put("us",times).put("endUs",end));
        Sample doubleSize=new Sample(Bitmap.createScaledBitmap(doc,1350,1238,true));
        measure("chat",new Sample[]{new Sample(chat,truth)},20);
        measure("attachment",new Sample[]{new Sample(doc)},20);
        measure("attachment2x",new Sample[]{doubleSize},15);
    }

    @Override public void onStart() {
        Bundle out=new Bundle();
        try {
            String mode=args.getString("mode","suite");
            if(mode.equals("monitors") && Build.VERSION.SDK_INT>=35) {
                CompletableFuture<Integer> count=new CompletableFuture<>();
                getContext().getSystemService(SystemHealthManager.class)
                    .getSupportedPowerMonitors(Runnable::run,items->count.complete(items.size()));
                emit(new JSONObject().put("monitors",count.get(3,TimeUnit.SECONDS)));
            } else {
                Sample first=synthetic("region",0);
                long t=System.nanoTime();
                engine=TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
                int create=us(t);
                t=System.nanoTime();
                String initial=recognize(first.pixels);
                int firstTime=us(t);
                emit(new JSONObject().put("case","cold").put("initUs",create)
                    .put("firstUs",firstTime).put("fromCreateUs",us(start)).put("chars",initial.length()));
                first.pixels.recycle();
                switch(mode) {
                    case "cold":break;
                    case "suite":
                        for(String kind:new String[]{"region","full","dark","half","small","tiny"})
                            measure(kind,set(kind,6),24);
                        break;
                    case "talk":talk();break;
                    case "scan":scan(false);break;
                    case "visible":scan(true);break;
                    case "idle":SystemClock.sleep(12000);break;
                    case "power":
                        String kind=args.getString("kind","region");
                        int count=Integer.parseInt(args.getString("count","200"));
                        require(count>=10 && count<=1000,"count");
                        measure(kind,set(kind,6),count);
                        break;
                    default:throw new IllegalArgumentException();
                }
                engine.close();
            }
            out.putString("stream","ocr_done");
            finish(Activity.RESULT_OK,out);
        } catch(Throwable e) {
            String reason=e.getClass().getSimpleName();
            if(e.getCause()!=null) reason+="_"+e.getCause().getClass().getSimpleName();
            if(e instanceof IllegalStateException && e.getMessage()!=null && e.getMessage().matches("[a-z_]{1,24}"))
                reason+="_"+e.getMessage();
            out.putString("stream","ocr_failed="+reason+"_"+e.getStackTrace()[0].getLineNumber());
            finish(Activity.RESULT_CANCELED,out);
        }
    }
}
