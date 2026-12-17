package dagger.hilt.android.qualifiers

/** Stand-in for Hilt's qualifier (no DI on the PC: engines are constructed directly). */
@Target(AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationContext
