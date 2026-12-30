<?xml version="1.0" encoding="utf-8"?>
<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:background="#0F1017"
    android:fillViewport="true">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:orientation="vertical"
        android:padding="24dp">

        <!-- App Header -->
        <LinearLayout
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:gravity="center_vertical"
            android:orientation="horizontal"
            android:layout_marginTop="12dp"
            android:layout_marginBottom="32dp">

            <ImageView
                android:layout_width="52dp"
                android:layout_height="52dp"
                android:src="@drawable/chiku_icon"
                android:contentDescription="Chiku AI Logo" />

            <LinearLayout
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1"
                android:orientation="vertical"
                android:layout_marginStart="16dp">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="Chiku AI"
                    android:textColor="#FFFFFF"
                    android:textSize="24sp"
                    android:textStyle="bold" />

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="Live Companion"
                    android:textColor="#8E92A4"
                    android:textSize="13sp" />
            </LinearLayout>
        </LinearLayout>

        <!-- Permissions Section -->
        <TextView
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="PERMISSIONS"
            android:textColor="#8E92A4"
            android:textSize="12sp"
            android:letterSpacing="0.08"
            android:layout_marginBottom="12dp" />

        <Button
            android:id="@+id/btnGrantPerms"
            android:layout_width="match_parent"
            android:layout_height="58dp"
            android:layout_marginBottom="10dp"
            android:backgroundTint="#1D202E"
            android:textColor="#FFFFFF"
            android:text="Grant Mic, Contacts &amp; Call Log"
            android:textAllCaps="false"
            android:textSize="15sp"
            android:gravity="center_vertical"
            android:paddingStart="20dp"
            android:paddingEnd="20dp" />

        <Button
            android:id="@+id/btnGrantOverlay"
            android:layout_width="match_parent"
            android:layout_height="58dp"
            android:layout_marginBottom="10dp"
            android:backgroundTint="#1D202E"
            android:textColor="#FFFFFF"
            android:text="Enable Overlay Permission"
            android:textAllCaps="false"
            android:textSize="15sp"
            android:gravity="center_vertical"
            android:paddingStart="20dp"
            android:paddingEnd="20dp" />

        <Button
            android:id="@+id/btnGrantAccessibility"
            android:layout_width="match_parent"
            android:layout_height="58dp"
            android:layout_marginBottom="28dp"
            android:backgroundTint="#1D202E"
            android:textColor="#FFFFFF"
            android:text="Enable Accessibility Service"
            android:textAllCaps="false"
            android:textSize="15sp"
            android:gravity="center_vertical"
            android:paddingStart="20dp"
            android:paddingEnd="20dp" />

        <!-- Controls Section -->
        <TextView
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="CONTROLS"
            android:textColor="#8E92A4"
            android:textSize="12sp"
            android:letterSpacing="0.08"
            android:layout_marginBottom="12dp" />

        <Button
            android:id="@+id/btnStartAi"
            android:layout_width="match_parent"
            android:layout_height="58dp"
            android:layout_marginBottom="12dp"
            android:backgroundTint="#0A84FF"
            android:textColor="#FFFFFF"
            android:text="Start Chiku AI"
            android:textAllCaps="false"
            android:textSize="16sp"
            android:textStyle="bold" />

        <Button
            android:id="@+id/btnStopAi"
            android:layout_width="match_parent"
            android:layout_height="58dp"
            android:layout_marginBottom="16dp"
            android:backgroundTint="#FF453A"
            android:textColor="#FFFFFF"
            android:text="Stop Chiku AI"
            android:textAllCaps="false"
            android:textSize="16sp"
            android:textStyle="bold" />

        <Button
            android:id="@+id/btnUpdateKey"
            android:layout_width="match_parent"
            android:layout_height="48dp"
            android:backgroundTint="#25293A"
            android:textColor="#A0A5B9"
            android:text="Change Gemini API Key"
            android:textAllCaps="false"
            android:textSize="14sp" />

    </LinearLayout>
</ScrollView>
