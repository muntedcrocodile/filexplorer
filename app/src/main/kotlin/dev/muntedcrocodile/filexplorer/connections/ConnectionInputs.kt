package dev.muntedcrocodile.filexplorer.connections

/** Snapshot checks PRECEDE array copies. None of these owners appear in public state. */
internal class CredentialInput(username:String,password:CharArray,domain:String,key:ByteArray?,phrase:CharArray?,val remember:Boolean):AutoCloseable{
 init{require(username.length in 1..1024&&domain.length<=1024&&password.size<=16384&&(key?.size?:0)<=1048576&&(phrase?.size?:0)<=16384)}
 private var username=username;private var domain=domain;private var password=password.copyOf();private var key=key?.copyOf();private var phrase=phrase?.copyOf()
 private var closed=false
 @Synchronized fun credential():ConnectionCredentials{check(!closed);return ConnectionCredentials(username,password,domain,key,phrase)}
 @Synchronized override fun close(){if(!closed){closed=true;password.fill('\u0000');key?.fill(0);phrase?.fill('\u0000');username="";domain="";password=charArrayOf();key=null;phrase=null}}
 override fun toString()="CredentialInput([redacted])"
}
internal class ImportInput(input:ByteArray,val kind:ConnectionImportKind):AutoCloseable{
 init{require(input.size in 1..kind.maximumPayloadBytes)}
 private var bytes=input.copyOf();private var closed=false
 @Synchronized fun supplied():ConnectionResult<ImportedConnectionBytes>{check(!closed);return when(kind){ConnectionImportKind.PRIVATE_KEY->PrivateKeyImport.supplied(bytes,PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT);ConnectionImportKind.PRIVATE_CA->PrivateCaImport.supplied(bytes,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT)}}
 @Synchronized override fun close(){if(!closed){closed=true;bytes.fill(0);bytes=byteArrayOf()}}
 override fun toString()="ImportInput([redacted])"
}
internal class MetadataInput(val form:ConnectionForm,ca:ByteArray?):AutoCloseable{
 init{require((ca?.size?:0)<=65536)}
 private val ca=ca?.copyOf()
 fun spec():ConnectionSpec{
  val pins=mutableListOf<String>();if(form.sshPins.isNotBlank()){
   var lines=0
   for(line in form.sshPins.lineSequence()){require(lines++<64&&line.length<=32768);if(line.isNotBlank()){require(pins.size<16);pins+=line}}
  }
  val port=form.port.toIntOrNull()?:throw IllegalArgumentException("Invalid bounded port")
  require(port in 1..65535)
  return ConnectionSpec(form.protocol,form.host,port,if(form.protocol==dev.muntedcrocodile.filexplorer.core.RemoteProtocol.SMB3)form.share else null,form.root,form.authentication,pins,ca)
 }
 override fun close(){ca?.fill(0)}
 override fun toString()="MetadataInput([public endpoint/trust metadata])"
}
