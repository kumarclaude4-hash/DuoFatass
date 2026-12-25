package com.duoshield.app.call;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.Toolbar;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.duoshield.app.BaseActivity;
import com.duoshield.app.R;
import com.duoshield.app.contacts.ContactManager;
import com.duoshield.app.db.AppDatabase;
import com.duoshield.app.db.CallRecord;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.firebase.auth.FirebaseAuth;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CallHistoryActivity extends BaseActivity {
    private static final int REQ_CALL_BACK = 4821;

    private CallHistoryAdapter adapter;
    private RecyclerView rvHistory;
    private View tvEmpty;
    private ExecutorService executor;
    private AppDatabase db;
    private boolean hasRecords = false;

    private CallRecord pendingCallBackRecord;
    private boolean pendingCallBackVideo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_call_history);
        Toolbar toolbar = findViewById(R.id.callHistoryToolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Calls");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());
        tvEmpty = findViewById(R.id.tvEmptyCallHistory);
        rvHistory = findViewById(R.id.rvCallHistory);
        rvHistory.setLayoutManager(new LinearLayoutManager(this));
        adapter = new CallHistoryAdapter(this::showDeleteDialog, this::startCallBack);
        rvHistory.setAdapter(adapter);
        db = AppDatabase.getInstance(this);
        executor = Executors.newSingleThreadExecutor();
        loadHistory();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (executor != null && !executor.isShutdown()) {
            loadHistory();
        }
    }

    private void loadHistory() {
        executor.execute(() -> {
            List<CallRecord> records = db.callHistoryDao().getAll();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                hasRecords = !records.isEmpty();
                adapter.setItems(records);
                tvEmpty.setVisibility(hasRecords ? View.GONE : View.VISIBLE);
                rvHistory.setVisibility(hasRecords ? View.VISIBLE : View.GONE);
                invalidateOptionsMenu();
            });
        });
    }

    private void startCallBack(CallRecord record, boolean video) {
        if (CallSession.isLive()) {
            Toast.makeText(this, "Already in a call", Toast.LENGTH_SHORT).show();
            CallSession.returnToCall(this);
            return;
        }
        if (record == null || TextUtils.isEmpty(record.partnerId)) {
            Toast.makeText(this, "Cannot start call — missing contact", Toast.LENGTH_SHORT).show();
            return;
        }
        String myUid = FirebaseAuth.getInstance().getUid();
        if (myUid == null || myUid.isEmpty()) {
            Toast.makeText(this, "Sign in required to place calls", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingCallBackRecord = record;
        pendingCallBackVideo = video;

        List<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (video && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (needed.isEmpty()) {
            launchCallBack(record, video);
        } else {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_CALL_BACK);
        }
    }

    private void launchCallBack(CallRecord record, boolean video) {
        String myUid = FirebaseAuth.getInstance().getUid();
        if (myUid == null || myUid.isEmpty()) return;
        com.duoshield.app.security.SafetyNumberCallGuard.guardOutgoingCall(
                this, record.partnerId, () -> launchCallBackNow(record, video, myUid));
    }

    private void launchCallBackNow(CallRecord record, boolean video, String myUid) {
        String chatId = ContactManager.buildChatId(myUid, record.partnerId);
        Intent intent = new Intent(this, CallActivity.class);
        // CallActivity lives in its own task (see AndroidManifest taskAffinity).
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(CallActivity.EXTRA_IS_CALLER,    true);
        intent.putExtra(CallActivity.EXTRA_IS_VIDEO,     video);
        intent.putExtra(CallActivity.EXTRA_MY_UID,       myUid);
        intent.putExtra(CallActivity.EXTRA_CALLEE_ID,    record.partnerId);
        intent.putExtra(CallActivity.EXTRA_PARTNER_NAME,
                TextUtils.isEmpty(record.partnerName) ? record.partnerId : record.partnerName);
        if (chatId != null && !chatId.isEmpty()) {
            intent.putExtra(CallActivity.EXTRA_CHAT_ID, chatId);
        }
        startActivity(intent);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CALL_BACK || pendingCallBackRecord == null) return;
        boolean audioGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (!audioGranted) {
            Toast.makeText(this, "Microphone permission required for calls", Toast.LENGTH_LONG).show();
            pendingCallBackRecord = null;
            return;
        }
        boolean useVideo = pendingCallBackVideo
                && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        CallRecord target = pendingCallBackRecord;
        pendingCallBackRecord = null;
        launchCallBack(target, useVideo);
    }

    private void showDeleteDialog(CallRecord record) {
        new MaterialAlertDialogBuilder(this)
                .setTitle("Delete entry")
                .setMessage("Remove this call from your history?")
                .setPositiveButton("Delete", (d, w) -> {
                    if (isDestroyed() || executor == null || executor.isShutdown()) return;
                    executor.execute(() -> {
                        db.callHistoryDao().deleteById(record.id);
                        loadHistory();
                    });
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(Menu.NONE, 1, Menu.NONE, "Clear all")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem clearItem = menu.findItem(1);
        if (clearItem != null) {
            clearItem.setVisible(hasRecords);
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == 1) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Clear call history")
                    .setMessage("All call history will be deleted. This cannot be undone.")
                    .setPositiveButton("Clear all", (d, w) -> {
                        if (isDestroyed() || executor == null || executor.isShutdown()) return;
                        executor.execute(() -> {
                            db.callHistoryDao().deleteAll();
                            loadHistory();
                        });
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (executor != null) executor.shutdown();
    }
}
