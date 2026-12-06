-dontwarn javax.el.BeanELResolver
-dontwarn javax.el.ELContext
-dontwarn javax.el.ELResolver
-dontwarn javax.el.ExpressionFactory
-dontwarn javax.el.FunctionMapper
-dontwarn javax.el.ValueExpression
-dontwarn javax.el.VariableMapper
-dontwarn org.ietf.jgss.GSSContext
-dontwarn org.ietf.jgss.GSSCredential
-dontwarn org.ietf.jgss.GSSException
-dontwarn org.ietf.jgss.GSSManager
-dontwarn org.ietf.jgss.GSSName
-dontwarn org.ietf.jgss.Oid

# SMBJ tracks closed sessions, trees and connections through MBassador, which finds the private
# @Handler methods and the handler invocation constructor by reflection. Without these rules R8
# strips them, so a graceful Connection.close() after Session.close() logs the session off again
# and waits out the whole SMB timeout for a reply SMBJ discards.
-keepclassmembers class * {
    @net.engio.mbassy.listener.Handler <methods>;
}
-keepclassmembers class * implements net.engio.mbassy.dispatch.IHandlerInvocation {
    public <init>(net.engio.mbassy.subscription.SubscriptionContext);
}
