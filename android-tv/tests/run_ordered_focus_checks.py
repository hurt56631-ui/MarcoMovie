"""Compile and exercise the actual focus graph against small Android view stubs."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "android-tv/src/main/java/com/pilipala/marcomovie/TvOrderedFocus.java"
VIEW = """
package android.view;
public class View {
    public static final int NO_ID=-1,VISIBLE=0,GONE=8;
    static int serial=1;
    int id=NO_ID,visibility=VISIBLE,up,down,left,right;
    boolean enabled=true,focusable=false,clickable=false;
    View parent;
    public static int generateViewId(){return serial++;}
    public int getId(){return id;} public void setId(int n){id=n;}
    public int getVisibility(){return visibility;} public void setVisibility(int n){visibility=n;}
    public boolean isFocusable(){return focusable;} public void setFocusable(boolean n){focusable=n;}
    public boolean isEnabled(){return enabled;} public void setEnabled(boolean n){enabled=n;}
    public boolean isClickable(){return clickable;} public void setClickable(boolean n){clickable=n;}
    public View getParent(){return parent;}
    public void setNextFocusUpId(int n){up=n;} public int getNextFocusUpId(){return up;}
    public void setNextFocusDownId(int n){down=n;} public int getNextFocusDownId(){return down;}
    public void setNextFocusLeftId(int n){left=n;} public int getNextFocusLeftId(){return left;}
    public void setNextFocusRightId(int n){right=n;} public int getNextFocusRightId(){return right;}
}
"""
GROUP = """
package android.view;
import java.util.*;
public class ViewGroup extends View {
    public static final int FOCUS_BLOCK_DESCENDANTS=393216;
    int descendantFocusability;
    List<View> children=new ArrayList<>();
    public void addView(View v){children.add(v);v.parent=this;}
    public int getChildCount(){return children.size();}
    public View getChildAt(int n){return children.get(n);}
    public int getDescendantFocusability(){return descendantFocusability;}
    public void setDescendantFocusability(int n){descendantFocusability=n;}
}
"""
LINEAR = """
package android.widget;
import android.view.ViewGroup;
public class LinearLayout extends ViewGroup {
    public static final int HORIZONTAL=0,VERTICAL=1;
    int orientation=VERTICAL;
    public int getOrientation(){return orientation;}
    public void setOrientation(int n){orientation=n;}
}
"""
CHECK = """
package com.pilipala.marcomovie;
import android.view.*;
import android.widget.LinearLayout;
import java.util.*;
public class OrderedFocusChecks {
    static int count;
    static View button(){View v=new View();v.setFocusable(true);return v;}
    static void expect(boolean pass,String label){if(!pass)throw new AssertionError(label);count++;}
    public static void main(String[] args){
        List<List<View>> rows=new ArrayList<>();
        View top=button(),a=button(),b=button(),c=button(),last=button(),footer=button();
        View hidden=button(),disabled=button();
        hidden.setVisibility(View.GONE);disabled.setEnabled(false);
        TvOrderedFocus.row(rows,top);
        TvOrderedFocus.row(rows,a,hidden,b,disabled,c);
        TvOrderedFocus.row(rows,last);
        TvOrderedFocus.row(rows,footer);
        TvOrderedFocus.wire(rows);
        expect(rows.size()==4,"four nonempty rows");
        expect(rows.get(1).size()==3,"hidden and disabled filtered");
        expect(a.getNextFocusRightId()==b.getId(),"right next");
        expect(b.getNextFocusLeftId()==a.getId(),"left previous");
        expect(c.getNextFocusRightId()==c.getId(),"right boundary");
        expect(a.getNextFocusLeftId()==a.getId(),"left boundary");
        expect(c.getNextFocusDownId()==last.getId(),"short row not skipped");
        expect(last.getNextFocusDownId()==footer.getId(),"footer follows last row");
        expect(last.getNextFocusUpId()==a.getId(),"up goes to adjacent row");
        expect(top.getNextFocusUpId()==top.getId(),"top boundary");
        expect(footer.getNextFocusDownId()==footer.getId(),"bottom boundary");
        int old=a.getId(); TvOrderedFocus.wire(rows);
        expect(a.getId()==old,"stable existing ids");
        LinearLayout outer=new LinearLayout(), strip=new LinearLayout();
        strip.setOrientation(LinearLayout.HORIZONTAL);
        View director=button(),actor=button(),review=button();
        strip.addView(director);strip.addView(actor);outer.addView(strip);outer.addView(review);
        rows.clear();TvOrderedFocus.tree(rows,outer);TvOrderedFocus.wire(rows);
        expect(rows.size()==2 && rows.get(0).size()==2,"nested horizontal cast row");
        expect(director.getNextFocusRightId()==actor.getId(),"actor follows director");
        expect(actor.getNextFocusDownId()==review.getId(),"cast to review");
        strip.setVisibility(View.GONE);
        rows.clear();TvOrderedFocus.tree(rows,outer);
        expect(rows.size()==1 && rows.get(0).get(0)==review,"hidden cast subtree skipped");
        strip.setVisibility(View.VISIBLE);
        strip.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        rows.clear();TvOrderedFocus.tree(rows,outer);
        expect(rows.size()==1 && rows.get(0).get(0)==review,"blocked descendants skipped");
        expect(TvOrderedFocus.column(6,2)==1,"column clamped");
        System.out.println("Ordered focus checks passed: "+count);
    }
}
"""
with tempfile.TemporaryDirectory(prefix="marco-ordered-focus-") as tmp:
    root=Path(tmp)
    sources={"android/view/View.java":VIEW,"android/view/ViewGroup.java":GROUP,
             "android/widget/LinearLayout.java":LINEAR,
             "com/pilipala/marcomovie/OrderedFocusChecks.java":CHECK}
    for name, content in sources.items():
        path=root/name
        path.parent.mkdir(parents=True,exist_ok=True)
        path.write_text(content,encoding="utf-8")
    java_home=os.environ.get("MARCOMOVIE_JDK") or os.environ.get("JAVA_HOME")
    javac=str(Path(java_home)/"bin"/"javac") if java_home else shutil.which("javac")
    java=str(Path(java_home)/"bin"/"java") if java_home else shutil.which("java")
    subprocess.run([javac,"-encoding","UTF-8","-d",str(root),str(SOURCE),
                    *[str(root/name) for name in sources]],check=True)
    subprocess.run([java,"-cp",str(root),"com.pilipala.marcomovie.OrderedFocusChecks"],check=True)
