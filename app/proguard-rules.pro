# Bouncy Castle finds its algorithms by class name.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
# smbj, its event bus and smbj-rpc refer to things Android does not have.
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
-dontwarn sun.security.x509.X509Key
-dontwarn java.rmi.UnmarshalException
-dontwarn javax.naming.**
-dontwarn javax.security.auth.login.**
# The event bus calls its handlers, and builds its parts, by reflection.
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class com.hierynomus.** { @net.engio.mbassy.listener.Handler *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
