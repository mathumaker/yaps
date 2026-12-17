package dagger.hilt.android.lifecycle

/** PC stand-in for the Hilt marker (the desktop shell constructs view models itself). */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class HiltViewModel
