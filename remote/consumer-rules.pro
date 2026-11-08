# SMBJ's synchronous MBassador bus discovers private @Handler methods reflectively.
# Its default invocation class is an annotation default with a reflective constructor.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,Signature
-keep @interface net.engio.mbassy.listener.Handler
-keepclassmembers class com.hierynomus.** {
    @net.engio.mbassy.listener.Handler <methods>;
}
-keepclassmembers class net.engio.mbassy.dispatch.ReflectiveHandlerInvocation {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}
