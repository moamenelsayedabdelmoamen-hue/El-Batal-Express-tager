package com.example

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MarkEmailRead
import androidx.compose.material.icons.filled.MarkEmailUnread
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.firestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Timestamp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class MerchantInboxItem(
    val id: String,
    val title: String,
    val body: String,
    val imageUrl: String?,
    val isRead: Boolean,
    val sentAt: Timestamp?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MerchantInboxScreen(onBack: () -> Unit) {
    val uid = Firebase.auth.currentUser?.uid
    val messages = remember { mutableStateListOf<MerchantInboxItem>() }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(uid) {
        if (uid.isNullOrBlank()) {
            loading = false
            error = "يرجى تسجيل الدخول مرة أخرى لعرض البريد الوارد."
            onDispose { }
        } else {
            val registration: ListenerRegistration = Firebase.firestore
                .collection("merchants")
                .document(uid)
                .collection("notifications")
                .orderBy("sentAt", Query.Direction.DESCENDING)
                .limit(100)
                .addSnapshotListener { snapshot, exception ->
                    if (exception != null) {
                        error = "تعذر تحميل الإشعارات. تحقق من الاتصال ثم حاول مرة أخرى."
                        loading = false
                        return@addSnapshotListener
                    }
                    messages.clear()
                    snapshot?.documents?.forEach { document ->
                        messages.add(
                            MerchantInboxItem(
                                id = document.id,
                                title = document.getString("title").orEmpty(),
                                body = document.getString("body").orEmpty(),
                                imageUrl = document.getString("imageUrl"),
                                isRead = document.getBoolean("isRead") == true,
                                sentAt = document.getTimestamp("sentAt")
                            )
                        )
                    }
                    error = null
                    loading = false
                }
            onDispose { registration.remove() }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("البريد الوارد", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "رجوع")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background)
        ) {
            if (loading) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(12.dp))
                    Text("جاري تحميل رسائل الإدارة...")
                }
            } else if (error != null) {
                Text(
                    text = error.orEmpty(),
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
            } else if (messages.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.NotificationsNone, contentDescription = null, modifier = Modifier.size(54.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text("لا توجد رسائل حتى الآن", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("ستظهر هنا الإشعارات والرسائل المرسلة من إدارة البطل إكسبريس.", modifier = Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(messages, key = { it.id }) { item ->
                        Card(
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (!item.isRead && !uid.isNullOrBlank()) {
                                    Firebase.firestore.collection("merchants").document(uid)
                                        .collection("notifications").document(item.id)
                                        .update("isRead", true, "readAt", FieldValue.serverTimestamp())
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (item.isRead) MaterialTheme.colorScheme.surface
                                else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            )
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(
                                        if (item.isRead) Icons.Default.MarkEmailRead else Icons.Default.MarkEmailUnread,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Text(item.title.ifBlank { "رسالة من الإدارة" }, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                                    if (!item.isRead) {
                                        Text("جديد", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(item.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                if (!item.imageUrl.isNullOrBlank()) {
                                    AsyncImage(
                                        model = item.imageUrl,
                                        contentDescription = "صورة مرفقة بالإشعار",
                                        modifier = Modifier.fillMaxWidth().height(190.dp),
                                        contentScale = androidx.compose.ui.layout.ContentScale.Fit
                                    )
                                }
                                val dateText = item.sentAt?.toDate()?.let {
                                    SimpleDateFormat("dd MMM yyyy - hh:mm a", Locale("ar")).format(it)
                                } ?: "—"
                                Text(dateText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
