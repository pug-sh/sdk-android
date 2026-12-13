package sh.pug.android

/** Marks what only a pug SDK built on this one calls, such as sdk-react-native. An app never needs it. */
@RequiresOptIn(message = "Only for a pug SDK built on this one, such as sdk-react-native")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
@MustBeDocumented
public annotation class WrapperApi
