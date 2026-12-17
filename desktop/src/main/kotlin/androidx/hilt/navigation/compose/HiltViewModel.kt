package androidx.hilt.navigation.compose

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel

/** No Hilt on the PC: the desktop shell builds each view model and passes it in explicitly. */
@Composable
inline fun <reified VM : ViewModel> hiltViewModel(): VM =
    error("${VM::class.simpleName}: pass the view model explicitly on the PC (no Hilt graph)")
