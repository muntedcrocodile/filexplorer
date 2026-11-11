package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.*
import android.text.style.ForegroundColorSpan
import android.view.inputmethod.BaseInputConnection
import android.widget.EditText
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.ui.*

/** Native IME owns composing text. Acknowledgements never replace a newer local buffer.
 * Programmatic navigation is refused during composition/pending edits, rather than clobber it. */
internal class NativeEditorBuffer(context:Context,private val changed:(String,Long,String,String,Int)->Boolean):EditText(context){
 private class EditorColorSpan(color:Int):ForegroundColorSpan(color)
 private var editingMode:Boolean?=null
 private var nativeKeys:android.text.method.KeyListener?=null
 private var binding:EditorWindow?=null;private var localSequence=0L;private var rendering=false;private var before=""
 var blocked:(String)->Unit={}
 init{
  tag="editor_buffer";textSize=11f;typeface=android.graphics.Typeface.MONOSPACE;setTextColor(context.color(R.color.wrap_fg));setBackgroundColor(context.color(R.color.wrap_bg))
  setPadding(context.dp(44),context.dp(6),context.dp(8),context.dp(6));gravity=android.view.Gravity.TOP or android.view.Gravity.START
  inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
  setHorizontallyScrolling(true);filters=arrayOf(InputFilter{_,start,end,dest,dstart,dend->if(dest.length.toLong()-(dend-dstart)+(end-start)>EditorScreenModel.WINDOW_CHARS){blocked("Native64Ki window limit: entire insertion rejected; existing text retained");dest.subSequence(dstart,dend)}else null});isSaveEnabled=false
  nativeKeys=keyListener
  addTextChangedListener(object:TextWatcher{
   override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){if(!rendering)before=s.toString()}
   override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){}
   override fun afterTextChanged(s:Editable?){if(rendering)return;val window=binding?:return;localSequence++
    if(!changed(window.lease,localSequence,before,s.toString(),selectionStart.coerceAtLeast(0)))blocked("Native buffer retained; action queue/refusal needs attention")
   }
  })
 }
 fun authorizeReset(){localSequence=binding?.sequence?:0}
 fun authorizeRetry(sequence:Long){localSequence=sequence}
 fun composing()=BaseInputConnection.getComposingSpanStart(text)>=0
 fun settled():Boolean=localSequence==(binding?.sequence?:localSequence)&&!composing()
 fun show(window:EditorWindow,editable:Boolean,spans:List<SyntaxSpan>,pending:String?,pendingEdit:EditorAction.Edit?=null){
  val previous=binding
  if(previous!=null&&previous.lease==window.lease&&window.sequence<localSequence)return
  if(previous!=null&&previous.lease!=window.lease&&(composing()||localSequence>previous.sequence)){blocked("Finish composition/await draft acknowledgement before replacing this window");return}
  if(pending!=null&&text.toString()!=window.text){
   if(previous==null){rendering=true;try{setText(pending);setSelection(length());localSequence=pendingEdit?.sequence?:window.sequence+1}finally{rendering=false}}
   binding=window.copy(start=pendingEdit?.windowStart?:window.start,lease=pendingEdit?.lease?:window.lease,text=pending,totalChars=null,firstLine=if(pendingEdit==null||pendingEdit.windowStart==window.start)window.firstLine else 0);return
  } // retain rejected native text visibly
  rendering=true
  try{
   if(text.toString()!=window.text){setText(window.text);setSelection(window.selectionStart.coerceIn(0,length()),window.selectionEnd.coerceIn(0,length()))}
   binding=window;localSequence=window.sequence
   if(editingMode!=editable){keyListener=if(editable)nativeKeys else null;if(editable)setRawInputType(android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);isCursorVisible=editable;editingMode=editable}
   text?.getSpans(0,length(),EditorColorSpan::class.java)?.forEach{text?.removeSpan(it)}
   for(span in spans){val start=(span.range.start-window.start).coerceIn(0,window.text.length.toLong()).toInt();val end=(span.range.end-window.start).coerceIn(0,window.text.length.toLong()).toInt();if(start<end)text?.setSpan(EditorColorSpan(context.color(when(span.kind){SpanKind.COMMENT->R.color.wrap_muted;SpanKind.STRING->R.color.wrap_focus;else->R.color.wrap_accent})),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)}
  }finally{rendering=false};invalidate()
 }
 val visibleWindow get()=binding
 fun selectGlobal(range:TextRange):Boolean{val w=binding?:return false;val a=(range.start-w.start).toInt();val b=(range.end-w.start).toInt();if(a in 0..length()&&b in a..length()&&!composing()){setSelection(a,b);return true};return false}
 override fun onDraw(canvas:Canvas){
  super.onDraw(canvas);val layout=layout?:return;val paint=Paint(paint).apply{color=context.color(R.color.wrap_muted);textSize=this@NativeEditorBuffer.textSize*.85f;textAlign=Paint.Align.RIGHT}
  val first=layout.getLineForVertical(scrollY);val last=layout.getLineForVertical(scrollY+height)
  for(line in first..minOf(last,first+256)){val y=layout.getLineBaseline(line)+totalPaddingTop-scrollY;canvas.drawText(if((binding?.firstLine?:1)>0)((binding?.firstLine?:1)+line).toString()else"?",context.dp(37).toFloat(),y.toFloat(),paint)}
 }
}
