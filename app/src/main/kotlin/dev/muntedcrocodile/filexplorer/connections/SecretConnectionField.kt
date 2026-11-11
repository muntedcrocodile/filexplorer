package dev.muntedcrocodile.filexplorer.connections

import android.content.Context
import android.os.Parcelable
import android.text.*
import android.util.SparseArray
import android.view.*
import android.view.autofill.AutofillValue
import android.view.inputmethod.*
import android.widget.EditText

/** No state/autofill/content-capture text export. IME no-learning is a request, not proof that
 * third-party keyboards or immutable upstream Strings can be erased. Only capture on Main. */
internal class SecretConnectionField(context:Context,private val bound:Int,masked:Boolean):EditText(context){
 var blocked:(()->Unit)?=null
 init{
  isSaveEnabled=false;isSaveFromParentEnabled=false;freezesText=false
  importantForAutofill=IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
  importantForContentCapture=IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
  setAutofillHints(*emptyArray())
  inputType=InputType.TYPE_CLASS_TEXT or (if(masked)InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
  imeOptions=imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_FULLSCREEN
  filters=arrayOf(InputFilter{_,a,b,dest,c,d->if(dest.length.toLong()-(d-c)+(b-a)>bound){blocked?.invoke();dest.subSequence(c,d)}else null})
  setSingleLine()
 }
 fun capture():CharArray{val current=text;require(current.length<=bound);return CharArray(current.length).also{TextUtils.getChars(current,0,current.length,it,0)}}
 fun clearOwnedView(){text.clear();clearComposingText()}
 override fun getAutofillType()=AUTOFILL_TYPE_NONE
 override fun getAutofillValue():AutofillValue?=null
 override fun autofill(value:AutofillValue?){}
 private fun withoutText(structure:ViewStructure){structure.setClassName(javaClass.name);structure.setAutofillType(AUTOFILL_TYPE_NONE);structure.setDataIsSensitive(true);structure.setText("")}
 override fun dispatchProvideAutofillStructure(structure:ViewStructure,flags:Int)=withoutText(structure)
 override fun onProvideAutofillStructure(structure:ViewStructure,flags:Int)=withoutText(structure)
 override fun onProvideContentCaptureStructure(structure:ViewStructure,flags:Int)=withoutText(structure)
 override fun onProvideStructure(structure:ViewStructure)=withoutText(structure)
 // TextView's save implementation can capture text/selection. This field deliberately
 // supplies no saved state, including to a direct caller, as well as disabling dispatch.
 @android.annotation.SuppressLint("MissingSuperCall")
 override fun onSaveInstanceState():Parcelable=BaseSavedState.EMPTY_STATE
 override fun dispatchSaveInstanceState(container:SparseArray<Parcelable>){}
 override fun onCreateInputConnection(outAttrs:EditorInfo):InputConnection?=super.onCreateInputConnection(outAttrs)?.also{
  outAttrs.imeOptions=outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
  outAttrs.setInitialSurroundingSubText("",0)
 }
}
