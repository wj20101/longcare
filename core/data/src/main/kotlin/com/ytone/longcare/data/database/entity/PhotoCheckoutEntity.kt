package com.ytone.longcare.data.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.ytone.longcare.model.CheckoutPhoto

enum class CheckoutPhase { PREPARED, SENDING, UNKNOWN, CONFIRMED }

@Entity(tableName = "photo_checkouts", indices = [Index(value = ["owner", "orderId", "planId"], unique = true)])
@TypeConverters(CheckoutPhotoConverter::class)
data class PhotoCheckoutEntity(
    @PrimaryKey val id: String,
    val owner: String,
    val orderId: Long,
    val planId: Int,
    val photos: List<CheckoutPhoto>,
    val phase: CheckoutPhase = CheckoutPhase.PREPARED,
    val minutes: Int? = null,
)

class CheckoutPhotoConverter {
    private val adapter = Moshi.Builder().build().adapter<List<CheckoutPhoto>>(
        Types.newParameterizedType(List::class.java, CheckoutPhoto::class.java),
    )
    @TypeConverter fun encode(photos: List<CheckoutPhoto>): String = adapter.toJson(photos)
    @TypeConverter fun decode(json: String): List<CheckoutPhoto> = requireNotNull(adapter.fromJson(json))
}
