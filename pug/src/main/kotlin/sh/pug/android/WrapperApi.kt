package sh.pug.android

/** Marks API that only a Pug SDK built on this one, such as sdk-react-native, calls. An app never needs it. */
@RequiresOptIn(message = "Only for a Pug SDK built on this one, such as sdk-react-native")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
@MustBeDocumented
public annotation class WrapperApi
