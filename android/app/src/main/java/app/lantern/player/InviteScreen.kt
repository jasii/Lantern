package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Accepting an invite from the sign-in screen (web `InvitePage`): paste a link or token, see what it is for,
 * then make the account. The server signs the new account straight in. Passwords and PINs stay in plain `remember`
 * so they never reach saved state.
 */
@Composable
internal fun InviteScreen(
    api: LanternApi,
    palette: LanternPalette,
    onBack: () -> Unit,
    onSignedIn: (SignInResult) -> Unit,
) {
    var server by rememberSaveable { mutableStateOf(api.serverUrl) }
    var pasted by remember { mutableStateOf("") }
    var ref by remember { mutableStateOf<InviteRef?>(null) }
    var info by remember { mutableStateOf<InviteLookup?>(null) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var householdName by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // From a form back to the paste box first, then out to sign-in.
    BackHandler { if (info != null) { info = null; error = "" } else onBack() }

    Column(
        modifier = Modifier.fillMaxSize().background(palette.bg).systemBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = palette.surface),
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val current = info
                val problem = current?.let { inviteProblem(it) }
                Text(if (current == null) "Have an invite link?" else if (problem != null) "Invite" else inviteHeading(current), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = palette.ink)

                if (current == null) {
                    Text("Paste the link you were sent, or just the code from the end of it.", color = palette.muted, fontSize = 13.sp)
                    LanternField(
                        value = pasted, onValueChange = { pasted = it }, singleLine = true,
                        label = { Text("Invite link or code") }, modifier = Modifier.fillMaxWidth(),
                    )
                    LanternField(
                        value = server, onValueChange = { server = it }, singleLine = true,
                        label = { Text("Server address") },
                        supportingText = { Text("A whole link brings its own address.") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    Button(
                        enabled = !busy,
                        onClick = {
                            error = ""
                            val parsed = parseInviteInput(pasted)
                            if (parsed == null) { error = "That doesn't look like an invite link. Paste the whole link or its code."; return@Button }
                            val address = parsed.serverUrl ?: server
                            scope.launch {
                                busy = true
                                api.lookupInvite(address, parsed.token).fold(
                                    onSuccess = { ref = parsed; server = address; info = it },
                                    onFailure = { error = friendlyError(it, "Couldn't open this link. Try again in a moment.") },
                                )
                                busy = false
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) { Text("Open invite", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                } else if (problem != null) {
                    Text(problem, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                } else {
                    Text(inviteIntro(current), color = palette.muted, fontSize = 13.sp)
                    if (inviteAsksName(current)) {
                        LanternField(
                            value = householdName, onValueChange = { householdName = it.take(60) }, singleLine = true,
                            label = { Text("Family name") }, modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    LanternField(
                        value = username, onValueChange = { username = it.take(40) }, singleLine = true,
                        label = { Text("Your name") }, modifier = Modifier.fillMaxWidth(),
                    )
                    LanternField(
                        value = password, onValueChange = { password = it }, singleLine = true,
                        label = { Text("Password") }, supportingText = { Text(PASSWORD_HINT) }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    LanternField(
                        value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true,
                        label = { Text("PIN (4 to 8 numbers)") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    Button(
                        enabled = !busy,
                        onClick = {
                            val bad = inviteFormProblem(current, username, password, pin, householdName)
                            if (bad != null) { error = bad; return@Button }
                            error = ""
                            val token = ref?.token ?: return@Button
                            scope.launch {
                                busy = true
                                api.acceptInvite(server, token, username, password, pin, if (inviteAsksName(current)) householdName else null).fold(
                                    onSuccess = { onSignedIn(it) },
                                    onFailure = { error = friendlyError(it, "Couldn't use this link. Try again.") },
                                )
                                busy = false
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) { Text(inviteSubmitLabel(current), fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                }
                TextButton(enabled = !busy, onClick = { if (info != null) { info = null; error = "" } else onBack() }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (info != null) "Use a different link" else "Back to sign in")
                }
            }
        }
    }
}
